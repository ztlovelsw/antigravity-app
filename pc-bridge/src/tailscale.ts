import { execFile } from 'node:child_process';
import os from 'node:os';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);

export interface TailscalePeer {
  id: string;
  hostName: string;
  dnsName: string;
  os: string;
  tailscaleIPs: string[];
  online: boolean;
  active: boolean;
  isSelf: boolean;
}

export interface TailscaleInfo {
  available: boolean;
  selfIp: string | null;
  selfHostName: string;
  selfDnsName: string;
  backendState: string;
  peers: TailscalePeer[];
}

const TAILSCALE_CACHE_TTL_MS = 10_000;
let cachedTailscale: { info: TailscaleInfo; at: number } | null = null;
let inFlightTailscale: Promise<TailscaleInfo> | null = null;

export async function getTailscaleInfo(forceRefresh = false): Promise<TailscaleInfo> {
  if (!forceRefresh && cachedTailscale && Date.now() - cachedTailscale.at < TAILSCALE_CACHE_TTL_MS) {
    return cachedTailscale.info;
  }
  if (!forceRefresh && inFlightTailscale) {
    return inFlightTailscale;
  }

  const req = fetchTailscaleInfoUncached().then((info) => {
    cachedTailscale = { info, at: Date.now() };
    return info;
  }).finally(() => {
    if (inFlightTailscale === req) inFlightTailscale = null;
  });
  inFlightTailscale = req;
  return req;
}

async function fetchTailscaleInfoUncached(): Promise<TailscaleInfo> {
  const fallbackHost = os.hostname();
  try {
    const { stdout } = await execFileAsync('tailscale', ['status', '--json'], {
      timeout: 5000,
      windowsHide: true,
    });
    const data = JSON.parse(stdout);
    const self = data.Self ?? {};
    const selfIps: string[] = Array.isArray(self.TailscaleIPs) ? self.TailscaleIPs : [];
    const ipv4 = selfIps.find((ip) => /^\d+\.\d+\.\d+\.\d+$/.test(ip)) ?? selfIps[0] ?? null;

    const peers: TailscalePeer[] = [];
    if (self.ID) {
      peers.push({
        id: String(self.ID),
        hostName: String(self.HostName || fallbackHost),
        dnsName: String(self.DNSName || '').replace(/\.$/, ''),
        os: String(self.OS || process.platform),
        tailscaleIPs: selfIps,
        online: Boolean(self.Online ?? true),
        active: true,
        isSelf: true,
      });
    }

    const peerMap = data.Peer && typeof data.Peer === 'object' ? data.Peer : {};
    for (const key of Object.keys(peerMap)) {
      const p = peerMap[key];
      peers.push({
        id: String(p.ID || key),
        hostName: String(p.HostName || 'unknown'),
        dnsName: String(p.DNSName || '').replace(/\.$/, ''),
        os: String(p.OS || 'unknown'),
        tailscaleIPs: Array.isArray(p.TailscaleIPs) ? p.TailscaleIPs : [],
        online: Boolean(p.Online),
        active: Boolean(p.Active),
        isSelf: false,
      });
    }

    peers.sort((a, b) => Number(b.isSelf) - Number(a.isSelf) || Number(b.online) - Number(a.online));

    return {
      available: Boolean(ipv4),
      selfIp: ipv4,
      selfHostName: String(self.HostName || fallbackHost),
      selfDnsName: String(self.DNSName || '').replace(/\.$/, ''),
      backendState: String(data.BackendState || 'Unknown'),
      peers,
    };
  } catch {
    // Fallback to checking local network interfaces for 100.64.0.0/10 Tailscale CGNAT address
    const nets = os.networkInterfaces();
    let tsIp: string | null = null;
    for (const ifaces of Object.values(nets)) {
      for (const iface of ifaces ?? []) {
        if (iface.family === 'IPv4' && !iface.internal && isTailscaleIp(iface.address)) {
          tsIp = iface.address;
          break;
        }
      }
      if (tsIp) break;
    }
    return {
      available: Boolean(tsIp),
      selfIp: tsIp,
      selfHostName: fallbackHost,
      selfDnsName: '',
      backendState: tsIp ? 'Running (Interface)' : 'Unavailable',
      peers: [],
    };
  }
}

export function normalizeIpAddress(raw: string | undefined | null): string {
  const trimmed = (raw ?? '').trim().toLowerCase().replace(/^\[|\]$/g, '');
  if (!trimmed) return '';
  if (trimmed.startsWith('::ffff:')) {
    return trimmed.slice(7);
  }
  return trimmed;
}

export function isTailscaleIp(ip: string): boolean {
  const clean = normalizeIpAddress(ip);
  if (!clean) return false;
  if (clean.startsWith('fd7a:115c:a1e0:')) return true;
  const parts = clean.split('.').map(Number);
  if (parts.length !== 4 || parts.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) return false;
  // CGNAT 100.64.0.0/10
  return parts[0] === 100 && parts[1] >= 64 && parts[1] <= 127;
}
