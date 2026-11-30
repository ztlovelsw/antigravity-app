import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import express, { type NextFunction, type Request, type Response } from 'express';
import QRCode from 'qrcode';
import { WebSocketServer, WebSocket } from 'ws';
import {
  AuthManager,
  DEFAULT_DEVICE_SCOPES,
  type AuthenticatedPrincipal,
  type AuthenticatedRequest,
  type AuthRevocationEvent,
  type TrustedPeerBinding,
} from './auth.js';
import { AgyRunner, type StreamEvent } from './agy-runner.js';
import {
  CloudflaredManager,
  installCloudflaredBinary,
  type CloudflaredConfigPatch,
  type CloudflaredInfo,
} from './cloudflared.js';
import {
  addMcpServer,
  getAgyVersion,
  listMcpServers,
  listModels,
  listPlugins,
  listSkills,
  listSlashCommands,
  readSettings,
  readSkillContent,
  removeMcpServer,
  setMcpEnabled,
  setPluginEnabled,
  updateSettings,
} from './config.js';
import {
  getConversationTranscriptPage,
  listArtifacts,
  listConversations,
  readArtifact,
} from './conversations.js';
import { parseWsClientFrame, validatePromptRequest } from './schemas.js';
import { SecurityPolicyManager, type BridgeSecurityPolicyPatch } from './security.js';
import { getTailscaleInfo, isTailscaleIp, normalizeIpAddress, type TailscaleInfo } from './tailscale.js';
import {
  getConversationContext,
  getQuotaSummary,
  getQuotaSummaryLive,
  invalidateQuotaCache,
} from './telemetry.js';
import { buildContentDisposition, parseByteRange } from './file-types.js';
import {
  AttachmentStore,
  getDefaultAttachmentStore,
  browseHostDirectories,
  createHostDirectory,
  getGitOverview,
  getTrustedWorkspaceDescriptors,
  inspectWorkspaceFile,
  listWorkspaceFiles,
  openWorkspaceFileForStreaming,
  readWorkspaceFile,
  resolveTrustedWorkspace,
  runQuickCommand,
  searchWorkspaceFiles,
  toPublicAttachment,
  trustWorkspaceDirectory,
} from './workspace.js';

interface CliOptions {
  help: boolean;
  installCloudflared: boolean;
  port?: number;
  cloudflared: CloudflaredConfigPatch;
  security: BridgeSecurityPolicyPatch;
}

function parseCliArgs(argv: string[]): CliOptions {
  const opts: CliOptions = {
    help: false,
    installCloudflared: false,
    cloudflared: {},
    security: {},
  };

  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--help' || arg === '-h') {
      opts.help = true;
    } else if (arg === '--install-cloudflared') {
      opts.installCloudflared = true;
    } else if (arg === '--cloudflared') {
      opts.cloudflared.enabled = true;
    } else if (arg === '--no-cloudflared') {
      opts.cloudflared.enabled = false;
    } else if (arg === '--allow-terminal') {
      opts.security.allowTerminal = true;
    } else if (arg === '--disallow-terminal') {
      opts.security.allowTerminal = false;
    } else if (arg === '--allow-skip-permissions') {
      opts.security.allowSkipPermissions = true;
    } else if (arg === '--disallow-skip-permissions') {
      opts.security.allowSkipPermissions = false;
    } else if (arg.startsWith('--port=')) {
      const n = Number(arg.slice('--port='.length));
      if (Number.isInteger(n) && n > 0 && n <= 65535) opts.port = n;
    } else if (arg === '--port' && argv[i + 1]) {
      const n = Number(argv[++i]);
      if (Number.isInteger(n) && n > 0 && n <= 65535) opts.port = n;
    } else if (arg.startsWith('--cloudflared-mode=')) {
      const mode = arg.slice('--cloudflared-mode='.length).trim().toLowerCase();
      if (mode === 'quick' || mode === 'token' || mode === 'external') {
        opts.cloudflared.mode = mode;
      }
    } else if (arg.startsWith('--cloudflared-token=')) {
      opts.cloudflared.tunnelToken = arg.slice('--cloudflared-token='.length).trim();
      opts.cloudflared.enabled = true;
    } else if (arg.startsWith('--cloudflared-url=')) {
      opts.cloudflared.customUrl = arg.slice('--cloudflared-url='.length).trim();
    } else if (arg.startsWith('--cloudflared-protocol=')) {
      const proto = arg.slice('--cloudflared-protocol='.length).trim().toLowerCase();
      if (proto === 'auto' || proto === 'http2' || proto === 'quic') {
        opts.cloudflared.protocol = proto;
      }
    } else if (arg.startsWith('--cloudflared-bin=')) {
      opts.cloudflared.binaryPath = arg.slice('--cloudflared-bin='.length).trim();
    }
  }

  return opts;
}

function printCliHelp(): void {
  console.log(`
Antigravity Remote — PC Bridge

Usage:
  node dist/index.js [options]

Options:
  --port=<port>                        Port to bind locally (default: 18765 or AGY_BRIDGE_PORT)
  --cloudflared                        Enable Cloudflared tunnel channel on startup
  --no-cloudflared                     Disable Cloudflared tunnel channel for this run
  --cloudflared-mode=<quick|token|external>
                                       Select tunnel mode (default: quick)
  --cloudflared-token=<token>          Run named Cloudflare Tunnel with token (implies enabled)
  --cloudflared-url=<https://...>      Public URL for named/external tunnel mode
  --cloudflared-protocol=<auto|http2|quic>
                                       Cloudflared transport protocol (default: auto)
  --cloudflared-bin=<path>             Path to cloudflared executable
  --install-cloudflared                Download official cloudflared binary to ~/.antigravity-remote/bin
  --allow-terminal                     Allow paired mobile clients to execute workspace terminal commands
  --allow-skip-permissions             Allow clients to request --dangerously-skip-permissions
  -h, --help                           Show this help message
`);
}

const cli = parseCliArgs(process.argv.slice(2));

export interface BridgeRuntimeDeps {
  port?: number;
  auth?: AuthManager;
  security?: SecurityPolicyManager;
  runner?: AgyRunner;
  cloudflared?: CloudflaredManager;
  attachmentStore?: AttachmentStore;
  resolveWorkspace?: typeof resolveTrustedWorkspace;
  openFileForStreaming?: typeof openWorkspaceFileForStreaming;
  resolveTailscalePeer?: (req: http.IncomingMessage) => Promise<TrustedPeerBinding | null>;
  desktopHostToken?: string;
}

export function createBridgeRuntime(deps: BridgeRuntimeDeps = {}) {
const PORT = deps.port ?? cli.port ?? Number(process.env.AGY_BRIDGE_PORT || 18765);
const PAIR_CSRF_TOKEN = crypto.randomBytes(24).toString('base64url');
const DESKTOP_HOST_TOKEN = (deps.desktopHostToken ?? process.env.AGY_BRIDGE_DESKTOP_TOKEN ?? '').trim();
const BRIDGE_STARTED_AT_MS = Date.now();
const activeWsServers: WebSocketServer[] = [];
const wsPrincipalMap = new WeakMap<WebSocket, AuthenticatedPrincipal>();
let activeBoundAddresses: string[] = [];
let requestGracefulShutdown: (() => void) | null = null;
const auth = deps.auth ?? new AuthManager();
const security = deps.security ?? new SecurityPolicyManager({ cliOverrides: cli.security });
const runner = deps.runner ?? new AgyRunner();
const store = deps.attachmentStore ?? getDefaultAttachmentStore();
const resolveWorkspaceFn = deps.resolveWorkspace ?? resolveTrustedWorkspace;
const openFileForStreamingFn = deps.openFileForStreaming ?? openWorkspaceFileForStreaming;

async function defaultResolveDirectTailscalePeer(req: http.IncomingMessage): Promise<TrustedPeerBinding | null> {
  for (const h of PROXY_HEADERS) {
    if (req.headers[h] !== undefined) return null;
  }
  if (isLoopbackSocket(req.socket.remoteAddress)) return null;
  const remoteIp = normalizeIpAddress(req.socket.remoteAddress);
  if (!remoteIp || !isTailscaleIp(remoteIp)) return null;

  let ts = await getTailscaleInfo();
  const findPeer = (info: TailscaleInfo) =>
    info.peers.find((p) => !p.isSelf && p.tailscaleIPs.some((ip) => normalizeIpAddress(ip) === remoteIp));

  let matched = findPeer(ts);
  if (!matched && ts.peers.length > 0) {
    ts = await getTailscaleInfo(true);
    matched = findPeer(ts);
  }
  if (matched) {
    return {
      tailscalePeerId: matched.id,
      tailscaleIps: Array.from(new Set([remoteIp, ...matched.tailscaleIPs.map(normalizeIpAddress).filter(Boolean)])),
      tailscaleHostName: matched.hostName,
    };
  }
  if (ts.peers.length === 0) {
    // Fallback when tailscale CLI is unavailable and bridge runs on the OS Tailscale interface directly
    return { tailscaleIps: [remoteIp] };
  }
  return null;
}

const resolveTailscalePeerFn = deps.resolveTailscalePeer ?? defaultResolveDirectTailscalePeer;

function bindPeerIdentityAsync(principal: AuthenticatedPrincipal | undefined, req: http.IncomingMessage): void {
  if (!principal || principal.isLegacy) return;
  void resolveTailscalePeerFn(req)
    .then((peer) => {
      if (peer) {
        auth.recordDeviceIdentity(principal.deviceId, { peer }, { silent: true });
      }
    })
    .catch(() => {
      // ignore background peer binding errors
    });
}

function closeRevokedWsConnections(event: AuthRevocationEvent): void {
  const reason = event.kind === 'legacy' ? 'Legacy token revoked' : 'Device token revoked';
  for (const wss of activeWsServers) {
    for (const client of wss.clients) {
      const principal = wsPrincipalMap.get(client);
      if (!principal) continue;
      const matches =
        event.kind === 'legacy'
          ? principal.isLegacy
          : !principal.isLegacy && principal.deviceId === event.deviceId;
      if (!matches) continue;
      wsPrincipalMap.delete(client);
      try {
        if (client.readyState === WebSocket.OPEN) {
          client.close(4001, reason);
        } else if (client.readyState === WebSocket.CONNECTING) {
          client.terminate();
        }
      } catch {
        // ignore close failure
      }
    }
  }
}

auth.onRevoked(closeRevokedWsConnections);

runner.on('stream', (ev: StreamEvent) => {
  if (ev.type === 'result' || ev.type === 'error' || ev.type === 'aborted') {
    invalidateQuotaCache(true);
  }
});
const cloudflared = deps.cloudflared ?? new CloudflaredManager(PORT, cli.cloudflared);
const app = express();
app.disable('x-powered-by');

// Small default JSON limit for unauthenticated / normal endpoints; large upload parsing happens ONLY after auth.
const defaultJsonParser = express.json({ limit: '512kb' });
const uploadJsonParser = express.json({ limit: '28mb' });

app.use((req, res, next) => {
  // Never parse streaming binary uploads or large JSON uploads before auth runs
  if (req.path === '/api/uploads' || req.path === '/api/uploads/stream') {
    next();
    return;
  }
  defaultJsonParser(req, res, next);
});

// ---------- Request Origin & Security Helpers ----------

const PROXY_HEADERS = [
  'cf-ray',
  'cf-connecting-ip',
  'cf-visitor',
  'cf-ipcountry',
  'x-forwarded-for',
  'x-forwarded-host',
  'x-forwarded-proto',
  'x-real-ip',
  'forwarded',
  'via',
];

function isLoopbackSocket(remoteAddress: string | undefined): boolean {
  const remote = remoteAddress || '';
  return remote === '127.0.0.1' || remote === '::1' || remote === '::ffff:127.0.0.1';
}

function isSameOriginHeader(headerValue: string | undefined, hostHeader: string | undefined): boolean {
  if (!headerValue || !hostHeader) return false;
  try {
    const parsed = new URL(headerValue);
    return (parsed.protocol === 'http:' || parsed.protocol === 'https:') && parsed.host.toLowerCase() === hostHeader.toLowerCase();
  } catch {
    return false;
  }
}

function isDirectLocalRequest(req: Request): boolean {
  if (!isLoopbackSocket(req.socket.remoteAddress)) return false;
  for (const h of PROXY_HEADERS) {
    if (req.headers[h] !== undefined) return false;
  }
  const hostHeader = (req.headers.host || '').toLowerCase();
  const hostname = hostHeader.startsWith('[')
    ? hostHeader.slice(0, hostHeader.indexOf(']') + 1)
    : hostHeader.split(':')[0];
  return hostname === '127.0.0.1' || hostname === 'localhost' || hostname === '[::1]';
}

function requireDirectLocal(req: Request, res: Response, next: NextFunction): void {
  res.setHeader('Cache-Control', 'no-store, no-cache, must-revalidate');
  res.setHeader('Vary', 'Origin');
  if (!isDirectLocalRequest(req)) {
    res.status(403).send('Pairing dashboard is strictly restricted to direct localhost access on this PC.');
    return;
  }

  // Strictly block cross-origin browser reads/writes to the local management dashboard
  const origin = typeof req.headers.origin === 'string' ? req.headers.origin : undefined;
  if (origin && !isSameOriginHeader(origin, req.headers.host)) {
    res.status(403).json({ error: 'Cross-origin access to local management dashboard is forbidden.' });
    return;
  }

  const fetchSite = typeof req.headers['sec-fetch-site'] === 'string' ? req.headers['sec-fetch-site'] : '';
  if (fetchSite && fetchSite !== 'same-origin' && fetchSite !== 'none') {
    res.status(403).json({ error: 'Cross-site access to local management dashboard is forbidden.' });
    return;
  }

  const desktopTokenHeader =
    typeof req.headers['x-bridge-desktop-token'] === 'string' ? req.headers['x-bridge-desktop-token'] : '';
  const desktopTokenMatch =
    DESKTOP_HOST_TOKEN.length >= 16 &&
    desktopTokenHeader.length === DESKTOP_HOST_TOKEN.length &&
    crypto.timingSafeEqual(Buffer.from(desktopTokenHeader, 'utf8'), Buffer.from(DESKTOP_HOST_TOKEN, 'utf8'));

  if (desktopTokenHeader && !desktopTokenMatch) {
    res.status(403).json({ error: 'Invalid desktop host token.' });
    return;
  }

  // State-changing dashboard operations require either a trusted per-launch desktop host token
  // or both same-origin and per-process CSRF token (for local browser /pair).
  if (req.method !== 'GET' && req.method !== 'HEAD') {
    if (!desktopTokenMatch) {
      const referer = typeof req.headers.referer === 'string' ? req.headers.referer : undefined;
      const validSource =
        isSameOriginHeader(origin, req.headers.host) || isSameOriginHeader(referer, req.headers.host);
      const csrf = typeof req.headers['x-pair-csrf'] === 'string' ? req.headers['x-pair-csrf'] : '';
      const csrfMatch =
        csrf.length === PAIR_CSRF_TOKEN.length &&
        crypto.timingSafeEqual(Buffer.from(csrf, 'utf8'), Buffer.from(PAIR_CSRF_TOKEN, 'utf8'));
      if (!validSource || !csrfMatch) {
        res.status(403).json({ error: 'Invalid CSRF token or request origin.' });
        return;
      }
    }
  }

  next();
}

function getClientKey(req: Request): string {
  const cfIp = typeof req.headers['cf-connecting-ip'] === 'string' ? req.headers['cf-connecting-ip'].trim() : '';
  const cfInfo = cloudflared.getInfo();
  if (cfIp && isLoopbackSocket(req.socket.remoteAddress) && (cfInfo.running || cfInfo.mode === 'external')) {
    return `cf:${cfIp}`;
  }
  return req.socket.remoteAddress || 'unknown';
}

type QrChannelChoice = 'auto' | 'cloudflared' | 'tailscale';

interface QrPairPayload {
  v: number;
  host: string;
  port: number;
  pairingCode: string;
  name: string;
  machineId?: string;
  useHttps?: boolean;
  tunnelUrl?: string;
  channel?: QrChannelChoice;
}

function buildPairingQrPayload(
  ts: TailscaleInfo,
  cf: CloudflaredInfo,
  preferred: QrChannelChoice = 'auto'
): QrPairPayload {
  const name = ts.selfHostName || os.hostname();
  const machineId = auth.getMachineId();
  const pairingCode = auth.getActivePairingCode().code;
  const tunnelUrl = cf.publicUrl || undefined;
  const tailscaleIp = ts.selfIp || undefined;

  if (preferred === 'tailscale' || (!tunnelUrl && tailscaleIp)) {
    return {
      v: 3,
      host: tailscaleIp || '127.0.0.1',
      port: PORT,
      pairingCode,
      name,
      machineId,
      useHttps: false,
      channel: 'tailscale',
    };
  }

  if (preferred === 'auto' && tailscaleIp && tunnelUrl) {
    return {
      v: 3,
      host: tailscaleIp,
      port: PORT,
      pairingCode,
      name,
      machineId,
      useHttps: false,
      tunnelUrl,
      channel: 'auto',
    };
  }

  if (tunnelUrl) {
    try {
      const parsed = new URL(tunnelUrl);
      const useHttps = parsed.protocol === 'https:';
      const parsedPort = parsed.port ? Number(parsed.port) : useHttps ? 443 : 80;
      return {
        v: 3,
        host: parsed.hostname,
        port: parsedPort,
        pairingCode,
        name,
        machineId,
        useHttps,
        tunnelUrl,
        channel: 'cloudflared',
      };
    } catch {
      // fall through to loopback
    }
  }

  return {
    v: 3,
    host: '127.0.0.1',
    port: PORT,
    pairingCode,
    name,
    machineId,
    useHttps: false,
    channel: 'tailscale',
  };
}

function hasForbiddenRemoteBinaryPath(body: unknown): boolean {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return false;
  const rec = body as Record<string, unknown>;
  return Object.prototype.hasOwnProperty.call(rec, 'binaryPath') && rec.binaryPath !== undefined && rec.binaryPath !== null;
}

function parseCloudflaredPatch(
  body: unknown,
  options: { allowBinaryPath?: boolean } = {}
): CloudflaredConfigPatch {
  const b = (body && typeof body === 'object' && !Array.isArray(body) ? body : {}) as Record<string, unknown>;
  const patch: CloudflaredConfigPatch = {};
  if (typeof b.enabled === 'boolean') patch.enabled = b.enabled;
  if (b.mode === 'quick' || b.mode === 'token' || b.mode === 'external') patch.mode = b.mode;
  if (typeof b.tunnelToken === 'string') patch.tunnelToken = b.tunnelToken;
  if (typeof b.customUrl === 'string') patch.customUrl = b.customUrl;
  if (b.protocol === 'auto' || b.protocol === 'http2' || b.protocol === 'quic') patch.protocol = b.protocol;
  if (options.allowBinaryPath !== false && typeof b.binaryPath === 'string') {
    patch.binaryPath = b.binaryPath;
  }
  return patch;
}

function paramStr(val: string | string[] | undefined): string {
  if (Array.isArray(val)) return val[0] ?? '';
  return typeof val === 'string' ? val : '';
}

function parseSecurityPatch(body: unknown): BridgeSecurityPolicyPatch {
  const b = (body && typeof body === 'object' ? body : {}) as Record<string, unknown>;
  const patch: BridgeSecurityPolicyPatch = {};
  if (typeof b.allowTerminal === 'boolean') patch.allowTerminal = b.allowTerminal;
  if (typeof b.allowSkipPermissions === 'boolean') patch.allowSkipPermissions = b.allowSkipPermissions;
  if (typeof b.allowHostBrowse === 'boolean') patch.allowHostBrowse = b.allowHostBrowse;
  return patch;
}

// ---------- Public Health & Pairing Endpoints ----------

// Minimal public liveness endpoint: exposes no host metadata, IPs, tunnel URLs, or subprocess probes.
app.get('/api/health', (_req, res) => {
  res.setHeader('Cache-Control', 'no-store');
  res.json({
    ok: true,
    service: 'antigravity-pc-bridge',
    timestamp: new Date().toISOString(),
  });
});

app.post('/api/pair/exchange', async (req, res) => {
  res.setHeader('Cache-Control', 'no-store, no-cache, must-revalidate');
  const clientKey = getClientKey(req);
  const limit = auth.checkPairingRateLimit(clientKey);
  if (!limit.allowed) {
    res.setHeader('Retry-After', String(limit.retryAfterSec));
    res.status(429).json({
      error: `Too many failed pairing attempts. Please retry in ${limit.retryAfterSec}s.`,
    });
    return;
  }

  const code = typeof req.body?.code === 'string' ? req.body.code : '';
  const deviceName = typeof req.body?.deviceName === 'string' ? req.body.deviceName : 'Android Device';
  const clientId = typeof req.body?.clientId === 'string' ? req.body.clientId : undefined;
  if (!auth.consumePairingCode(code)) {
    auth.recordPairingFailure(clientKey);
    res.status(403).json({ error: 'Invalid or expired 6-digit pairing code.' });
    return;
  }

  auth.resetPairingFailures(clientKey);
  const peer = await resolveTailscalePeerFn(req);
  const issued = auth.issueDeviceToken(deviceName, DEFAULT_DEVICE_SCOPES, { clientId, peer });
  security.recordAudit({
    action: 'device_paired',
    deviceId: issued.deviceId,
    deviceName,
    detail: peer?.tailscaleHostName || peer?.tailscaleIps?.[0],
    allowed: true,
  });

  const ts = await getTailscaleInfo();
  const cf = cloudflared.getInfo();
  res.json({
    ok: true,
    token: issued.token,
    deviceId: issued.deviceId,
    machineId: auth.getMachineId(),
    scopes: issued.scopes,
    hostName: ts.selfHostName || os.hostname(),
    tailscaleIp: ts.selfIp,
    port: PORT,
    cloudflaredUrl: cf.publicUrl,
    cloudflaredAvailable: Boolean(cf.publicUrl),
  });
});

/**
 * Allows a previously authenticated & connected machine to reconnect without entering
 * a new 6-digit pairing code:
 *  - Path A: valid Bearer token (works over both Tailscale and Cloudflared, even after tunnel URL rotation)
 *  - Path B: direct WireGuard-authenticated Tailscale peer previously paired and not revoked
 */
app.post('/api/pair/reconnect', async (req, res) => {
  res.setHeader('Cache-Control', 'no-store, no-cache, must-revalidate');
  const clientKey = getClientKey(req);
  const deviceName = typeof req.body?.deviceName === 'string' ? req.body.deviceName : undefined;
  const clientId = typeof req.body?.clientId === 'string' ? req.body.clientId : undefined;

  const authHeader = req.headers.authorization;
  const headerBearer = authHeader?.startsWith('Bearer ') ? authHeader.slice(7).trim() : undefined;
  const bodyToken = typeof req.body?.token === 'string' ? req.body.token.trim() : undefined;
  const candidateToken = headerBearer || bodyToken || undefined;

  const peer = await resolveTailscalePeerFn(req);

  // Path A: Existing valid credential (e.g. Quick Tunnel URL changed or QR re-scanned)
  if (candidateToken) {
    const principal = auth.authenticateToken(candidateToken);
    if (principal) {
      if (!principal.isLegacy) {
        auth.recordDeviceIdentity(principal.deviceId, { deviceName, clientId, peer }, { silent: true });
      }
      security.recordAudit({
        action: 'device_reconnected_token',
        deviceId: principal.deviceId,
        deviceName: deviceName || principal.deviceName,
        detail: peer?.tailscaleHostName || peer?.tailscaleIps?.[0],
        allowed: true,
      });
      const ts = await getTailscaleInfo();
      const cf = cloudflared.getInfo();
      res.json({
        ok: true,
        reused: true,
        reissued: false,
        token: candidateToken,
        deviceId: principal.deviceId,
        machineId: auth.getMachineId(),
        scopes: principal.scopes,
        hostName: ts.selfHostName || os.hostname(),
        tailscaleIp: ts.selfIp,
        port: PORT,
        cloudflaredUrl: cf.publicUrl,
        cloudflaredAvailable: Boolean(cf.publicUrl),
      });
      return;
    }
  }

  // Path B: Direct Tailscale peer previously authenticated and not revoked
  const limit = auth.checkPairingRateLimit(clientKey);
  if (!limit.allowed) {
    res.setHeader('Retry-After', String(limit.retryAfterSec));
    res.status(429).json({
      ok: false,
      error: `Too many failed pairing attempts. Please retry in ${limit.retryAfterSec}s.`,
    });
    return;
  }

  if (peer) {
    const reissued = auth.reissueTrustedPeerToken({ peer, clientId, deviceName });
    if (reissued) {
      auth.resetPairingFailures(clientKey);
      security.recordAudit({
        action: 'device_reconnected_trusted_peer',
        deviceId: reissued.deviceId,
        deviceName: reissued.deviceName,
        detail: peer.tailscaleHostName || peer.tailscaleIps?.[0],
        allowed: true,
      });
      const ts = await getTailscaleInfo();
      const cf = cloudflared.getInfo();
      res.json({
        ok: true,
        reused: true,
        reissued: true,
        token: reissued.token,
        deviceId: reissued.deviceId,
        machineId: auth.getMachineId(),
        scopes: reissued.scopes,
        hostName: ts.selfHostName || os.hostname(),
        tailscaleIp: ts.selfIp,
        port: PORT,
        cloudflaredUrl: cf.publicUrl,
        cloudflaredAvailable: Boolean(cf.publicUrl),
      });
      return;
    }
  }

  res.status(401).json({
    ok: false,
    requiresPairingCode: true,
    error: '当前机器尚未完成认证或凭据已吊销，请输入 6 位配对码完成配对。',
  });
});

// ---------- Localhost-Only Pairing & Tunnel Control Dashboard ----------

async function buildPairDashboardState(qrChoiceRaw?: string) {
  const [ts] = await Promise.all([getTailscaleInfo(), cloudflared.refreshBinary()]);
  const cf = cloudflared.getInfo();
  const pairing = auth.getActivePairingCode();
  const qrChoice: QrChannelChoice =
    qrChoiceRaw === 'cloudflared' || qrChoiceRaw === 'tailscale' ? qrChoiceRaw : 'auto';
  const qrPayload = buildPairingQrPayload(ts, cf, qrChoice);
  const qrDataUrl = await QRCode.toDataURL(JSON.stringify(qrPayload), { width: 260, margin: 2 });

  let connectedClientsCount = 0;
  for (const wss of activeWsServers) {
    for (const client of wss.clients) {
      if (client.readyState === WebSocket.OPEN) {
        connectedClientsCount += 1;
      }
    }
  }

  return {
    hostName: ts.selfHostName || os.hostname(),
    port: PORT,
    pid: process.pid,
    desktopManaged: DESKTOP_HOST_TOKEN.length >= 16,
    startedAt: new Date(BRIDGE_STARTED_AT_MS).toISOString(),
    uptimeSec: Math.max(0, Math.floor((Date.now() - BRIDGE_STARTED_AT_MS) / 1000)),
    activeRunsCount: runner.getActiveRuns().length,
    connectedClientsCount,
    boundAddresses: [...activeBoundAddresses],
    tailscale: ts,
    cloudflared: cf,
    security: security.getPolicy(),
    devices: auth.listDevices(),
    hasLegacyToken: auth.hasLegacyToken(),
    auditLogs: security.getRecentAuditEntries(30),
    pairing: {
      code: pairing.code,
      expiresAt: pairing.expiresAt,
      expiresInMinutes: Math.max(1, Math.round((pairing.expiresAt - Date.now()) / 60000)),
    },
    qrChannel: qrChoice,
    qrPayload,
    qrDataUrl,
  };
}

app.get('/pair/api/state', requireDirectLocal, async (req, res) => {
  const qrChoice = typeof req.query.qrChannel === 'string' ? req.query.qrChannel : 'auto';
  res.json(await buildPairDashboardState(qrChoice));
});

app.post('/pair/api/pair/refresh-code', requireDirectLocal, (_req, res) => {
  res.json(auth.generatePairingCode());
});

app.post('/pair/api/security', requireDirectLocal, (req, res) => {
  const patch = parseSecurityPatch(req.body);
  const policy = security.updatePolicy(patch);
  security.recordAudit({
    action: 'update_security_policy',
    deviceId: 'pc-local-dashboard',
    detail: JSON.stringify(policy),
    allowed: true,
  });
  res.json({ ok: true, security: policy });
});

app.post('/pair/api/devices/:id/revoke', requireDirectLocal, (req, res) => {
  const deviceId = paramStr(req.params.id);
  const ok = auth.revokeDevice(deviceId);
  security.recordAudit({
    action: 'revoke_device',
    deviceId: 'pc-local-dashboard',
    detail: deviceId,
    allowed: ok,
  });
  res.json({ ok, devices: auth.listDevices() });
});

app.post('/pair/api/devices/revoke-legacy', requireDirectLocal, (_req, res) => {
  auth.revokeLegacyToken();
  security.recordAudit({
    action: 'revoke_legacy_token',
    deviceId: 'pc-local-dashboard',
    allowed: true,
  });
  res.json({ ok: true, hasLegacyToken: auth.hasLegacyToken() });
});

app.post('/pair/api/cloudflared/start', requireDirectLocal, async (req, res) => {
  try {
    const patch = parseCloudflaredPatch(req.body);
    const info = await cloudflared.start(Object.keys(patch).length > 0 ? patch : undefined, 9000);
    res.json({ ok: true, cloudflared: info });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.post('/pair/api/cloudflared/stop', requireDirectLocal, async (_req, res) => {
  try {
    const info = await cloudflared.stop(true);
    res.json({ ok: true, cloudflared: info });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.post('/pair/api/cloudflared/config', requireDirectLocal, async (req, res) => {
  try {
    const patch = parseCloudflaredPatch(req.body);
    const info = await cloudflared.updateConfig(patch, true);
    res.json({ ok: true, cloudflared: info });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.post('/pair/api/cloudflared/install', requireDirectLocal, async (_req, res) => {
  try {
    const info = await cloudflared.installBinary();
    res.json({ ok: true, cloudflared: info });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.post('/pair/api/shutdown', requireDirectLocal, (_req, res) => {
  res.json({ ok: true, shuttingDown: true });
  setTimeout(() => {
    requestGracefulShutdown?.();
  }, 50);
});

app.get('/pair', requireDirectLocal, async (req, res) => {
  const initialState = await buildPairDashboardState(
    typeof req.query.qrChannel === 'string' ? req.query.qrChannel : 'auto'
  );
  const initialJson = JSON.stringify(initialState).replace(/</g, '\\u003c');
  const csrfJson = JSON.stringify(PAIR_CSRF_TOKEN).replace(/</g, '\\u003c');

  res.setHeader('Content-Type', 'text/html; charset=utf-8');
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('X-Frame-Options', 'DENY');
  res.send(`<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>Antigravity Remote — 配对与安全控制</title>
<style>
  :root { color-scheme: light; --bg:#F8FAFD; --card:#FFFFFF; --surface:#F0F4F9; --primary:#0B57D0; --primary-bg:#E8F0FE; --green:#146C2E; --green-bg:#E6F4EA; --warn:#B06000; --warn-bg:#FEF7E0; --err:#B3261E; --err-bg:#FCE8E6; --text:#1F1F1F; --muted:#5F6368; --border:#E1E3E1; }
  * { box-sizing:border-box; }
  body { margin:0; font-family:'Google Sans','Segoe UI',system-ui,sans-serif; background:var(--bg); color:var(--text); min-height:100vh; display:flex; align-items:center; justify-content:center; padding:24px; }
  .layout { display:grid; grid-template-columns:minmax(340px,430px) minmax(360px,500px); gap:20px; max-width:960px; width:100%; align-items:start; }
  @media (max-width:860px) { .layout { grid-template-columns:1fr; max-width:480px; } }
  .card { background:var(--card); border-radius:28px; padding:28px; box-shadow:0 4px 24px rgba(11,87,208,0.08); border:1px solid var(--border); }
  .center { text-align:center; }
  .badge { display:inline-flex; align-items:center; gap:8px; background:var(--primary-bg); color:var(--primary); font-weight:600; font-size:13px; padding:6px 14px; border-radius:999px; margin-bottom:14px; }
  h1 { margin:0 0 8px; font-size:22px; font-weight:600; }
  h2 { margin:0; font-size:17px; font-weight:600; }
  p.sub { margin:0 0 18px; color:var(--muted); font-size:14px; line-height:1.5; }
  .seg { display:flex; gap:6px; background:var(--surface); padding:4px; border-radius:999px; margin-bottom:16px; }
  .seg button { flex:1; border:0; background:transparent; padding:8px 10px; border-radius:999px; font-size:12px; font-weight:600; color:var(--muted); cursor:pointer; transition:all .15s; }
  .seg button.active { background:#FFF; color:var(--primary); box-shadow:0 1px 4px rgba(0,0,0,0.08); }
  .qr { background:var(--surface); padding:16px; border-radius:24px; display:inline-block; margin-bottom:16px; }
  .qr img { display:block; border-radius:12px; width:240px; height:240px; }
  .code-box { background:var(--surface); border-radius:18px; padding:14px 16px; margin-bottom:14px; display:flex; align-items:center; justify-content:space-between; text-align:left; }
  .code-label { font-size:12px; color:var(--muted); margin-bottom:2px; }
  .code { font-size:28px; font-weight:700; letter-spacing:6px; color:var(--primary); font-family:ui-monospace,Consolas,monospace; }
  .meta { font-size:13px; color:#444746; background:var(--bg); border-radius:14px; padding:12px 14px; text-align:left; font-family:ui-monospace,Consolas,monospace; }
  .meta div { margin:4px 0; word-break:break-all; }
  .section-head { display:flex; align-items:center; justify-content:space-between; gap:10px; margin-bottom:14px; }
  .pill { display:inline-flex; align-items:center; gap:6px; border-radius:999px; font-size:12px; font-weight:600; padding:4px 10px; }
  .pill.ok { background:var(--green-bg); color:var(--green); }
  .pill.warn { background:var(--warn-bg); color:var(--warn); }
  .pill.err { background:var(--err-bg); color:var(--err); }
  .pill.off { background:var(--surface); color:var(--muted); }
  .box { background:var(--bg); border:1px solid var(--border); border-radius:18px; padding:14px; margin-bottom:14px; }
  .url-row { display:flex; align-items:center; gap:8px; background:#FFF; border:1px solid var(--border); border-radius:12px; padding:8px 10px; margin-top:8px; font-family:ui-monospace,Consolas,monospace; font-size:12px; word-break:break-all; }
  .url-row span { flex:1; color:var(--primary); font-weight:600; }
  .row { display:flex; gap:8px; align-items:center; flex-wrap:wrap; margin-top:10px; }
  .toggle-row { display:flex; align-items:center; justify-content:space-between; gap:12px; padding:6px 0; font-size:13px; }
  .dev-row { display:flex; align-items:center; justify-content:space-between; gap:8px; padding:6px 0; border-top:1px solid var(--border); font-size:12px; }
  .dev-row:first-child { border-top:0; }
  label.field { display:block; margin-top:10px; font-size:12px; font-weight:600; color:var(--muted); }
  input[type=text], input[type=password], select { width:100%; margin-top:4px; padding:9px 12px; border-radius:12px; border:1px solid #C4C7C5; font-size:13px; font-family:inherit; background:#FFF; }
  button.btn { border:0; border-radius:999px; padding:9px 16px; font-size:13px; font-weight:600; cursor:pointer; background:var(--primary); color:#FFF; }
  button.btn:disabled { opacity:.55; cursor:not-allowed; }
  button.tonal { border:0; border-radius:999px; padding:8px 14px; font-size:12px; font-weight:600; cursor:pointer; background:var(--primary-bg); color:var(--primary); }
  button.danger { border:0; border-radius:999px; padding:6px 12px; font-size:12px; font-weight:600; cursor:pointer; background:var(--err-bg); color:var(--err); }
  button.ghost { border:1px solid var(--border); border-radius:999px; padding:6px 12px; font-size:12px; font-weight:600; cursor:pointer; background:#FFF; color:var(--text); }
  details { margin-top:10px; }
  summary { font-size:12px; color:var(--muted); cursor:pointer; font-weight:600; }
  pre.logs { margin:8px 0 0; padding:10px; background:#1E1F22; color:#E8EAED; border-radius:12px; font-size:11px; line-height:1.45; max-height:160px; overflow:auto; white-space:pre-wrap; word-break:break-all; }
  .hint { font-size:12px; color:var(--muted); line-height:1.5; margin-top:6px; }
</style>
</head>
<body>
  <div class="layout">
    <div class="card center">
      <div class="badge" id="heroBadge">Antigravity Bridge</div>
      <h1>连接 Antigravity 手机端</h1>
      <p class="sub">首次扫码将通过<b>一次性配对码</b>为该设备签发独立可吊销凭据；已认证连接过的机器后续无需再次输入 6 位配对码。</p>

      <div class="seg" id="qrTabs">
        <button data-ch="auto" class="active">自动/双通道</button>
        <button data-ch="cloudflared">Cloudflared</button>
        <button data-ch="tailscale">Tailscale</button>
      </div>

      <div class="qr"><img id="qrImg" alt="Pairing QR Code" /></div>

      <div class="code-box">
        <div>
          <div class="code-label" id="codeLabel">6 位一次性配对码</div>
          <div class="code" id="pairCode">------</div>
        </div>
        <button class="tonal" id="refreshCodeBtn">刷新配对码</button>
      </div>

      <div class="meta" id="pairMeta"></div>
    </div>

    <div class="card">
      <div class="section-head">
        <h2>Cloudflared 隧道通讯通道</h2>
        <span class="pill off" id="cfPill">检测中</span>
      </div>

      <div class="box" id="cfInstallBox" style="display:none;">
        <div style="font-size:13px;font-weight:600;">未检测到 cloudflared 客户端</div>
        <div class="hint">点击下方按钮自动下载官方校验版本，或使用 <code>winget install Cloudflare.cloudflared</code>。</div>
        <div class="row">
          <button class="btn" id="cfInstallBtn">一键下载安装 cloudflared</button>
        </div>
      </div>

      <div class="box">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;">
          <span style="font-size:13px;font-weight:600;">隧道公网地址 (HTTPS / WSS)</span>
          <span class="hint" id="cfVersion" style="margin:0;"></span>
        </div>
        <div class="url-row">
          <span id="cfUrlText">尚未开启隧道</span>
          <button class="ghost" id="copyUrlBtn" style="display:none;">复制</button>
        </div>
        <div class="hint" id="cfStatusHint"></div>
        <div class="row">
          <button class="btn" id="cfStartBtn">开启隧道</button>
          <button class="danger" id="cfStopBtn" style="display:none;">停止隧道</button>
        </div>
      </div>

      <div class="box">
        <div style="font-size:13px;font-weight:600;margin-bottom:4px;">PC 端安全权限策略（默认最小权限）</div>
        <div class="toggle-row">
          <span>允许手机端执行终端命令</span>
          <input id="secTerminal" type="checkbox" />
        </div>
        <div class="toggle-row">
          <span>允许跳过 AGY 权限检查</span>
          <input id="secSkipPerms" type="checkbox" />
        </div>
        <div class="toggle-row">
          <span>允许浏览宿主机目录以添加工作区</span>
          <input id="secHostBrowse" type="checkbox" />
        </div>
      </div>

      <div class="box">
        <div style="font-size:13px;font-weight:600;margin-bottom:6px;">已配对设备管理</div>
        <div id="deviceList" class="hint">暂无独立配对设备</div>
      </div>

      <div class="box">
        <div style="font-size:13px;font-weight:600;margin-bottom:4px;">隧道运行配置</div>
        <label class="field">隧道模式
          <select id="cfMode">
            <option value="quick">Quick Tunnel (零配置 *.trycloudflare.com)</option>
            <option value="token">Named Tunnel (Cloudflare Token 固定域名)</option>
            <option value="external">外部已运行隧道 (手动指定公网 URL)</option>
          </select>
        </label>
        <label class="field">传输协议
          <select id="cfProtocol">
            <option value="auto">auto (自动协商，QUIC 不通时自动降级 HTTP/2)</option>
            <option value="http2">http2 (TCP 443，复杂网络/防火墙推荐)</option>
            <option value="quic">quic (UDP 7844，低延迟)</option>
          </select>
        </label>
        <label class="field" id="cfTokenWrap" style="display:none;">Tunnel Token
          <input id="cfToken" type="password" placeholder="粘贴 Cloudflare Zero Trust Tunnel Token（留空保持已保存）" />
        </label>
        <label class="field" id="cfCustomUrlWrap" style="display:none;">固定公网域名 URL
          <input id="cfCustomUrl" type="text" placeholder="https://agy.yourdomain.com" />
        </label>
        <div class="row">
          <button class="tonal" id="cfSaveBtn">保存配置</button>
        </div>
      </div>

      <div class="box" style="margin-bottom:0;">
        <div class="section-head" style="margin-bottom:6px;">
          <span style="font-size:13px;font-weight:600;">Tailscale 内网通道</span>
          <span class="pill off" id="tsPill">检测中</span>
        </div>
        <div class="hint" id="tsText" style="margin-top:0;"></div>
        <details>
          <summary>查看 Cloudflared 运行日志</summary>
          <pre class="logs" id="cfLogs">(暂无日志)</pre>
        </details>
      </div>
    </div>
  </div>

<script>
const PAIR_CSRF = ${csrfJson};
let currentQrChannel = 'auto';
let appState = ${initialJson};
let busyAction = false;

function stateLabel(cf) {
  switch (cf.state) {
    case 'connected': return ['ok', '已连接 · ' + cf.connections + ' 路边缘链路'];
    case 'external': return ['ok', '外部隧道已配置'];
    case 'connecting': return ['warn', '边缘握手中...'];
    case 'starting': return ['warn', '正在启动隧道...'];
    case 'error': return ['err', '隧道异常'];
    case 'unavailable': return ['err', '未安装'];
    default: return ['off', '未开启'];
  }
}

function render(st) {
  appState = st;
  const cf = st.cloudflared || {};
  const ts = st.tailscale || {};
  const sec = st.security || {};

  document.getElementById('qrImg').src = st.qrDataUrl;
  document.getElementById('pairCode').textContent = st.pairing.code;
  document.getElementById('codeLabel').textContent = '6 位一次性配对码（约 ' + st.pairing.expiresInMinutes + ' 分钟内有效）';

  const qrCh = st.qrPayload.channel || 'auto';
  const badgeText = qrCh === 'cloudflared'
    ? 'Cloudflared Tunnel Bridge'
    : (st.qrPayload.tunnelUrl ? 'Tailscale + Cloudflared Dual Bridge' : 'Tailscale Encrypted Bridge');
  document.getElementById('heroBadge').textContent = badgeText;

  document.querySelectorAll('#qrTabs button').forEach(btn => {
    btn.classList.toggle('active', btn.dataset.ch === currentQrChannel);
  });

  const metaLines = [
    '<div><b>主机:</b> ' + escapeHtml(st.hostName) + '</div>',
    '<div><b>Tailscale:</b> ' + (ts.selfIp ? escapeHtml(ts.selfIp + ':' + st.port) : '未检测到') + '</div>',
    '<div><b>Cloudflared:</b> ' + (cf.publicUrl ? escapeHtml(cf.publicUrl) : '未开启') + '</div>',
    '<div><b>当前二维码路由:</b> ' + escapeHtml(st.qrPayload.tunnelUrl ? (qrCh === 'auto' ? '双通道自动优选' : qrCh) : (st.qrPayload.host + ':' + st.qrPayload.port)) + '</div>'
  ];
  document.getElementById('pairMeta').innerHTML = metaLines.join('');

  document.getElementById('secTerminal').checked = Boolean(sec.allowTerminal);
  document.getElementById('secSkipPerms').checked = Boolean(sec.allowSkipPermissions);
  document.getElementById('secHostBrowse').checked = Boolean(sec.allowHostBrowse);

  const devices = Array.isArray(st.devices) ? st.devices : [];
  const devEl = document.getElementById('deviceList');
  if (devices.length === 0 && !st.hasLegacyToken) {
    devEl.innerHTML = '暂无已配对设备';
  } else {
    const rows = devices.map(d => {
      const tsInfo = d.tailscaleHostName || d.tailscaleIp
        ? ' · Tailscale: ' + escapeHtml(d.tailscaleHostName ? (d.tailscaleIp ? d.tailscaleHostName + ' (' + d.tailscaleIp + ')' : d.tailscaleHostName) : d.tailscaleIp)
        : '';
      return '<div class="dev-row"><span><b>' + escapeHtml(d.name) + '</b> (' + escapeHtml(d.id) + ')' + tsInfo + '</span>' +
        '<button class="danger" data-revoke="' + escapeHtml(d.id) + '">吊销</button></div>';
    });
    if (st.hasLegacyToken) {
      rows.push('<div class="dev-row"><span><b>旧版共享令牌</b></span><button class="danger" data-revoke-legacy="1">吊销旧令牌</button></div>');
    }
    devEl.innerHTML = rows.join('');
  }

  const [cls, label] = stateLabel(cf);
  const pill = document.getElementById('cfPill');
  pill.className = 'pill ' + cls;
  pill.textContent = label;

  document.getElementById('cfInstallBox').style.display = cf.installed ? 'none' : 'block';
  document.getElementById('cfVersion').textContent = cf.version ? 'v' + cf.version : '';
  document.getElementById('cfUrlText').textContent = cf.publicUrl || (cf.running ? '正在向 Cloudflare 申请公网域名...' : '尚未开启隧道');
  document.getElementById('copyUrlBtn').style.display = cf.publicUrl ? 'inline-block' : 'none';

  let hint = '';
  if (cf.lastError) hint = '错误: ' + cf.lastError;
  else if (cf.state === 'connected') hint = '手机无需 Tailscale 即可通过此 HTTPS/WSS 地址安全连接。';
  else if (cf.state === 'connecting' || cf.state === 'starting') hint = '正在建立 Cloudflare 边缘连接，通常需要 2~6 秒...';
  else if (cf.installed) hint = '点击「开启隧道」即可生成一个无需公网 IP 的 HTTPS/WSS 通道。';
  document.getElementById('cfStatusHint').textContent = hint;

  document.getElementById('cfStartBtn').textContent = cf.running ? '重启隧道' : '开启隧道';
  document.getElementById('cfStopBtn').style.display = (cf.running || cf.enabled) ? 'inline-block' : 'none';

  const modeEl = document.getElementById('cfMode');
  const protoEl = document.getElementById('cfProtocol');
  if (document.activeElement !== modeEl) modeEl.value = cf.mode || 'quick';
  if (document.activeElement !== protoEl) protoEl.value = cf.protocol || 'auto';
  const customUrlEl = document.getElementById('cfCustomUrl');
  if (document.activeElement !== customUrlEl && !customUrlEl.dataset.dirty) {
    customUrlEl.value = cf.customUrl || '';
  }
  updateFormVisibility();

  const tsPill = document.getElementById('tsPill');
  tsPill.className = 'pill ' + (ts.available ? 'ok' : 'off');
  tsPill.textContent = ts.available ? '在线' : '未连接';
  document.getElementById('tsText').textContent = ts.available
    ? ('Tailscale IP: ' + ts.selfIp + ':' + st.port + ' (' + (ts.backendState || 'Running') + ')')
    : '当前未检测到 Tailscale 虚拟网卡，可直接使用 Cloudflared 隧道连接。';

  document.getElementById('cfLogs').textContent = (cf.recentLogs && cf.recentLogs.length)
    ? cf.recentLogs.join('\\n')
    : '(暂无日志)';
}

function updateFormVisibility() {
  const mode = document.getElementById('cfMode').value;
  document.getElementById('cfTokenWrap').style.display = mode === 'token' ? 'block' : 'none';
  document.getElementById('cfCustomUrlWrap').style.display = (mode === 'token' || mode === 'external') ? 'block' : 'none';
}

function escapeHtml(str) {
  return String(str || '').replace(/[&<>"']/g, s => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[s]));
}

async function pollState() {
  if (busyAction) return;
  try {
    const res = await fetch('/pair/api/state?qrChannel=' + encodeURIComponent(currentQrChannel), { cache: 'no-store' });
    if (res.ok) render(await res.json());
  } catch {}
}

async function postJson(url, body) {
  busyAction = true;
  try {
    const res = await fetch(url, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-Pair-Csrf': PAIR_CSRF
      },
      body: JSON.stringify(body || {})
    });
    const data = await res.json();
    if (!res.ok) alert(data.error || '操作失败');
    await pollState();
  } finally {
    busyAction = false;
  }
}

function readConfigPatch() {
  const mode = document.getElementById('cfMode').value;
  const protocol = document.getElementById('cfProtocol').value;
  const token = document.getElementById('cfToken').value.trim();
  const customUrl = document.getElementById('cfCustomUrl').value.trim();
  const patch = { mode, protocol };
  if (token) patch.tunnelToken = token;
  if (mode !== 'quick') patch.customUrl = customUrl;
  return patch;
}

document.getElementById('qrTabs').addEventListener('click', (e) => {
  const btn = e.target.closest('button[data-ch]');
  if (!btn) return;
  currentQrChannel = btn.dataset.ch;
  pollState();
});

document.getElementById('secTerminal').addEventListener('change', (e) => {
  postJson('/pair/api/security', { allowTerminal: e.target.checked });
});
document.getElementById('secSkipPerms').addEventListener('change', (e) => {
  postJson('/pair/api/security', { allowSkipPermissions: e.target.checked });
});
document.getElementById('secHostBrowse').addEventListener('change', (e) => {
  postJson('/pair/api/security', { allowHostBrowse: e.target.checked });
});
document.getElementById('deviceList').addEventListener('click', (e) => {
  const devBtn = e.target.closest('button[data-revoke]');
  if (devBtn) {
    postJson('/pair/api/devices/' + encodeURIComponent(devBtn.dataset.revoke) + '/revoke');
    return;
  }
  const legBtn = e.target.closest('button[data-revoke-legacy]');
  if (legBtn) {
    postJson('/pair/api/devices/revoke-legacy');
  }
});

document.getElementById('cfMode').addEventListener('change', updateFormVisibility);
document.getElementById('cfCustomUrl').addEventListener('input', (e) => { e.target.dataset.dirty = '1'; });
document.getElementById('refreshCodeBtn').addEventListener('click', () => postJson('/pair/api/pair/refresh-code'));
document.getElementById('cfStartBtn').addEventListener('click', () => postJson('/pair/api/cloudflared/start', readConfigPatch()));
document.getElementById('cfStopBtn').addEventListener('click', () => postJson('/pair/api/cloudflared/stop'));
document.getElementById('cfSaveBtn').addEventListener('click', async () => {
  await postJson('/pair/api/cloudflared/config', readConfigPatch());
  document.getElementById('cfToken').value = '';
  delete document.getElementById('cfCustomUrl').dataset.dirty;
});
document.getElementById('cfInstallBtn').addEventListener('click', async (e) => {
  const btn = e.target;
  btn.disabled = true;
  btn.textContent = '正在下载 cloudflared...';
  try {
    await postJson('/pair/api/cloudflared/install');
  } finally {
    btn.disabled = false;
    btn.textContent = '一键下载安装 cloudflared';
  }
});
document.getElementById('copyUrlBtn').addEventListener('click', async () => {
  const url = appState.cloudflared && appState.cloudflared.publicUrl;
  if (!url) return;
  await navigator.clipboard.writeText(url);
  const btn = document.getElementById('copyUrlBtn');
  btn.textContent = '已复制';
  setTimeout(() => { btn.textContent = '复制'; }, 1500);
});

render(appState);
setInterval(pollState, 2500);
</script>
</body>
</html>`);
});

// ---------- Protected Antigravity API ----------

app.use('/api', auth.middleware);
app.use('/api', (_req, res, next) => {
  res.setHeader('Cache-Control', 'no-store, no-cache, must-revalidate');
  next();
});

// Lightweight authenticated probe for fast channel selection (no model/version subprocesses)
app.get('/api/ping', async (req, res) => {
  const principal = (req as AuthenticatedRequest).principal;
  bindPeerIdentityAsync(principal, req);
  const ts = await getTailscaleInfo();
  const cf = cloudflared.getInfo();
  res.json({
    ok: true,
    machineId: auth.getMachineId(),
    deviceId: principal?.deviceId,
    hostName: ts.selfHostName || os.hostname(),
    tailscaleIp: ts.selfIp,
    cloudflaredUrl: cf.publicUrl,
    activeRunsCount: runner.getActiveRuns().length,
    timestamp: new Date().toISOString(),
  });
});

app.get('/api/status', async (req, res) => {
  const principal = (req as AuthenticatedRequest).principal;
  bindPeerIdentityAsync(principal, req);
  const [ts, agyVersion, models] = await Promise.all([
    getTailscaleInfo(),
    getAgyVersion(),
    listModels(),
    cloudflared.refreshBinary(),
  ]);
  const cf = cloudflared.getInfo();
  const settings = readSettings();
  const workspaceEntries = getTrustedWorkspaceDescriptors();
  res.json({
    machineId: auth.getMachineId(),
    deviceId: principal?.deviceId,
    hostName: ts.selfHostName || os.hostname(),
    agyVersion,
    platform: process.platform,
    tailscale: ts,
    cloudflared: cf,
    settings,
    security: security.getPolicy(),
    workspaces: workspaceEntries.map((w) => w.path),
    workspaceEntries,
    activeRuns: runner.getActiveRuns(),
    modelCount: models.length,
    quota: getQuotaSummary(),
  });
});

app.get('/api/quota', async (req, res) => {
  const forceRefresh = req.query.refresh === 'true' || req.query.refresh === '1';
  res.json(await getQuotaSummaryLive({ forceRefresh }));
});

// Streaming binary upload endpoint (zero full-file RAM buffering / no Base64 inflation)
app.post('/api/uploads/stream', auth.requireScope('chat'), async (req, res) => {
  try {
    const principal = (req as AuthenticatedRequest).principal!;
    const rawWs =
      (typeof req.headers['x-workspace-id'] === 'string' && req.headers['x-workspace-id']) ||
      (typeof req.headers['x-workspace'] === 'string' && req.headers['x-workspace']) ||
      (typeof req.query.workspaceId === 'string' && req.query.workspaceId) ||
      (typeof req.query.workspace === 'string' && req.query.workspace) ||
      undefined;
    const ws = resolveWorkspaceFn(rawWs);

    const rawNameHeader = typeof req.headers['x-file-name'] === 'string' ? req.headers['x-file-name'] : '';
    let fileName = 'attachment';
    if (rawNameHeader) {
      try {
        fileName = decodeURIComponent(rawNameHeader);
      } catch {
        fileName = rawNameHeader;
      }
    }
    const mimeType =
      (typeof req.headers['x-mime-type'] === 'string' && req.headers['x-mime-type']) ||
      (typeof req.headers['content-type'] === 'string' && req.headers['content-type']) ||
      'application/octet-stream';

    const expectedBytesHeader = Number(req.headers['content-length']);
    const expectedBytes =
      Number.isFinite(expectedBytesHeader) && expectedBytesHeader > 0 ? expectedBytesHeader : undefined;

    const saved = await store.saveStream({
      deviceId: principal.deviceId,
      workspaceId: ws.id,
      fileName,
      mimeType,
      stream: req,
      expectedBytes,
    });
    res.json({ ok: true, attachment: toPublicAttachment(saved) });
  } catch (err: unknown) {
    const statusCode =
      typeof (err as { statusCode?: unknown })?.statusCode === 'number'
        ? (err as { statusCode: number }).statusCode
        : 400;
    if (!res.headersSent && !res.destroyed) {
      if (!req.readableEnded && !req.destroyed) {
        res.setHeader('Connection', 'close');
        req.resume();
      }
      res.status(statusCode).json({ error: String((err as Error).message || err) });
    }
  }
});

// JSON Base64 upload endpoint (mounted strictly AFTER auth.middleware)
app.post('/api/uploads', auth.requireScope('chat'), uploadJsonParser, (req, res) => {
  try {
    const principal = (req as AuthenticatedRequest).principal!;
    const fileName = typeof req.body?.fileName === 'string' ? req.body.fileName : 'attachment';
    const mimeType = typeof req.body?.mimeType === 'string' ? req.body.mimeType : 'application/octet-stream';
    const dataBase64 = typeof req.body?.dataBase64 === 'string' ? req.body.dataBase64 : '';
    const workspaceArg =
      typeof req.body?.workspaceId === 'string'
        ? req.body.workspaceId
        : typeof req.body?.workspace === 'string'
          ? req.body.workspace
          : undefined;
    const ws = resolveWorkspaceFn(workspaceArg);
    const saved = store.saveBase64({
      deviceId: principal.deviceId,
      workspaceId: ws.id,
      fileName,
      mimeType,
      dataBase64,
    });
    res.json({ ok: true, attachment: toPublicAttachment(saved) });
  } catch (err: unknown) {
    const statusCode =
      typeof (err as { statusCode?: unknown })?.statusCode === 'number'
        ? (err as { statusCode: number }).statusCode
        : 400;
    res.status(statusCode).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/tailscale', async (_req, res) => {
  res.json(await getTailscaleInfo());
});

// Cloudflared Tunnel Management Endpoints
app.get('/api/channels/cloudflared', auth.requireScope('config'), async (_req, res) => {
  await cloudflared.refreshBinary();
  res.json(cloudflared.getInfo());
});

app.post('/api/channels/cloudflared/start', auth.requireScope('config'), async (req, res) => {
  if (hasForbiddenRemoteBinaryPath(req.body)) {
    res.status(403).json({
      error: 'Forbidden',
      message: 'Modifying cloudflared binaryPath is restricted to local PC management.',
    });
    return;
  }
  try {
    const patch = parseCloudflaredPatch(req.body, { allowBinaryPath: false });
    const info = await cloudflared.start(
      Object.keys(patch).length > 0 ? patch : undefined,
      8000,
      { allowBinaryPath: false }
    );
    res.json({ ok: true, cloudflared: info });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.post('/api/channels/cloudflared/stop', auth.requireScope('config'), async (_req, res) => {
  try {
    const info = await cloudflared.stop(true);
    res.json({ ok: true, cloudflared: info });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.patch('/api/channels/cloudflared/config', auth.requireScope('config'), async (req, res) => {
  if (hasForbiddenRemoteBinaryPath(req.body)) {
    res.status(403).json({
      error: 'Forbidden',
      message: 'Modifying cloudflared binaryPath is restricted to local PC management.',
    });
    return;
  }
  try {
    const patch = parseCloudflaredPatch(req.body, { allowBinaryPath: false });
    const info = await cloudflared.updateConfig(patch, true, { allowBinaryPath: false });
    res.json({ ok: true, cloudflared: info });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.post('/api/pair/refresh-code', auth.requireScope('config'), (_req, res) => {
  res.json(auth.generatePairingCode());
});

// Conversations & Transcripts & Artifacts
app.get('/api/conversations', auth.requireScope('chat'), (req, res) => {
  const query = typeof req.query.q === 'string' ? req.query.q : undefined;
  const workspace = typeof req.query.workspace === 'string' ? req.query.workspace : undefined;
  const limit = req.query.limit ? Number(req.query.limit) : 60;
  res.json({ conversations: listConversations({ query, workspace, limit }) });
});

app.get('/api/conversations/:id/messages', auth.requireScope('chat'), async (req, res) => {
  const convId = paramStr(req.params.id);
  const limit = req.query.limit ? Number(req.query.limit) : undefined;
  const beforeStep = req.query.beforeStep ? Number(req.query.beforeStep) : undefined;
  const page = await getConversationTranscriptPage(convId, { limit, beforeStep });
  res.json({
    conversationId: convId,
    messages: page.messages,
    hasMore: page.hasMore,
    nextBeforeStep: page.nextBeforeStep,
    totalCount: page.totalCount,
  });
});

app.get('/api/conversations/:id/context', auth.requireScope('chat'), (req, res) => {
  res.json(getConversationContext(paramStr(req.params.id)));
});

app.get('/api/conversations/:id/artifacts', auth.requireScope('files'), (req, res) => {
  const convId = paramStr(req.params.id);
  res.json({
    conversationId: convId,
    artifacts: listArtifacts(convId),
  });
});

app.get('/api/conversations/:id/artifact', auth.requireScope('files'), (req, res) => {
  const relPath = typeof req.query.path === 'string' ? req.query.path : '';
  const data = readArtifact(paramStr(req.params.id), relPath);
  if (!data) {
    res.status(404).json({ error: 'Artifact not found' });
    return;
  }
  res.json(data);
});

// Shared validated run execution for both HTTP and WebSocket
function executePromptRequest(
  rawBody: unknown,
  principal: AuthenticatedPrincipal
): { runId: string; deduplicated: boolean; status: string } {
  const validated = validatePromptRequest(rawBody);
  if (!validated.ok) {
    throw new Error(validated.error);
  }
  const req = validated.value;
  const ws = resolveWorkspaceFn(req.workspace);

  const policy = security.getPolicy();
  if (req.skipPermissions && !policy.allowSkipPermissions) {
    security.recordAudit({
      action: 'chat_skip_permissions',
      deviceId: principal.deviceId,
      deviceName: principal.deviceName,
      workspace: ws.path,
      allowed: false,
    });
    throw new Error('PC 端未开启「允许跳过 AGY 权限检查」，请先在本地 /pair 管理页启用');
  }

  if (req.skipPermissions) {
    security.recordAudit({
      action: 'chat_skip_permissions',
      deviceId: principal.deviceId,
      deviceName: principal.deviceName,
      workspace: ws.path,
      allowed: true,
    });
  }

  const attachmentIds: string[] = [];
  for (const att of req.attachments) {
    if (!att.id) {
      throw new Error('附件必须通过 /api/uploads 上传并使用服务端签发的附件 ID');
    }
    attachmentIds.push(att.id);
  }

  const verifiedAttachments =
    attachmentIds.length > 0
      ? store.resolveForRun({
          deviceId: principal.deviceId,
          workspaceId: ws.id,
          attachmentIds,
        })
      : [];

  return runner.startRun({
    runId: req.runId,
    prompt: req.prompt,
    conversationId: req.conversationId,
    workspace: ws.path,
    model: req.model,
    mode: req.mode,
    effort: req.effort,
    sandbox: req.sandbox,
    allowSkipPermissions: policy.allowSkipPermissions,
    skipPermissions: req.skipPermissions,
    attachments: verifiedAttachments.map((a) => ({
      id: a.id,
      name: a.name,
      fullPath: a.fullPath,
      uploadDir: a.uploadDir,
      mimeType: a.mimeType,
      isImage: a.isImage,
    })),
    deviceId: principal.deviceId,
  });
}

// Chat / Run Control
app.post('/api/chat/send', auth.requireScope('chat'), (req, res) => {
  try {
    const principal = (req as AuthenticatedRequest).principal!;
    const result = executePromptRequest(req.body, principal);
    res.json({ ok: true, ...result });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.post('/api/chat/abort', auth.requireScope('chat'), (req, res) => {
  const runId = typeof req.body?.runId === 'string' ? req.body.runId : '';
  const ok = runner.abortRun(runId);
  res.json({ ok });
});

app.get('/api/runs/active', auth.requireScope('chat'), (_req, res) => {
  res.json({ runs: runner.getActiveRuns() });
});

app.get('/api/runs/:runId', auth.requireScope('chat'), (req, res) => {
  const status = runner.getRunStatus(paramStr(req.params.runId));
  if (!status) {
    res.status(404).json({ error: 'Run not found' });
    return;
  }
  res.json(status);
});

// Models, Settings, Slash Commands, Skills, MCP, Plugins
app.get('/api/models', auth.requireScope('chat'), async (req, res) => {
  const refresh = req.query.refresh === 'true';
  res.json({ models: await listModels(refresh) });
});

app.get('/api/settings', auth.requireScope('config'), (_req, res) => {
  res.json({ settings: readSettings() });
});

app.patch('/api/settings', auth.requireScope('config'), (req, res) => {
  try {
    const updated = updateSettings(req.body ?? {});
    res.json({ settings: updated });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/slash-commands', auth.requireScope('chat'), (_req, res) => {
  res.json({ commands: listSlashCommands() });
});

app.get('/api/skills', auth.requireScope('chat'), (_req, res) => {
  res.json({ skills: listSkills() });
});

app.get('/api/skills/:name', auth.requireScope('chat'), (req, res) => {
  const content = readSkillContent(paramStr(req.params.name));
  if (!content) {
    res.status(404).json({ error: 'Skill not found' });
    return;
  }
  res.json(content);
});

app.get('/api/mcp', auth.requireScope('config'), async (_req, res) => {
  res.json({ servers: await listMcpServers() });
});

app.post('/api/mcp/:name/toggle', auth.requireScope('config'), async (req, res) => {
  try {
    const enabled = Boolean(req.body?.enabled);
    const output = await setMcpEnabled(paramStr(req.params.name), enabled);
    res.json({ ok: true, output, servers: await listMcpServers() });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.post('/api/mcp', auth.requireScope('config'), async (req, res) => {
  try {
    const name = String(req.body?.name ?? '').trim();
    const target = String(req.body?.target ?? '').trim();
    const type = (req.body?.type ?? 'stdio') as 'stdio' | 'http' | 'sse';
    if (!name || !target) {
      res.status(400).json({ error: 'name and target are required' });
      return;
    }
    const output = await addMcpServer(name, target, type);
    res.json({ ok: true, output, servers: await listMcpServers() });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.delete('/api/mcp/:name', auth.requireScope('config'), async (req, res) => {
  try {
    const output = await removeMcpServer(paramStr(req.params.name));
    res.json({ ok: true, output, servers: await listMcpServers() });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/plugins', auth.requireScope('config'), async (_req, res) => {
  res.json({ plugins: await listPlugins() });
});

app.post('/api/plugins/:name/toggle', auth.requireScope('config'), async (req, res) => {
  try {
    const enabled = Boolean(req.body?.enabled);
    const output = await setPluginEnabled(paramStr(req.params.name), enabled);
    res.json({ ok: true, output, plugins: await listPlugins() });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

// Workspace Files, Host Directory Browser, Trust & Git & Quick Terminal
app.get('/api/workspaces', auth.requireScope('files'), (_req, res) => {
  const workspaceEntries = getTrustedWorkspaceDescriptors();
  res.json({
    workspaces: workspaceEntries.map((w) => w.path),
    workspaceEntries,
  });
});

app.post('/api/workspaces/trust', auth.requireScope('config'), (req, res) => {
  try {
    const principal = (req as AuthenticatedRequest).principal!;
    const dirPath = typeof req.body?.path === 'string' ? req.body.path : '';
    const result = trustWorkspaceDirectory(dirPath);
    security.recordAudit({
      action: 'trust_workspace',
      deviceId: principal.deviceId,
      deviceName: principal.deviceName,
      workspace: result.workspace,
      allowed: true,
    });
    res.json(result);
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/host/directories', auth.requireScope('config'), (req, res) => {
  if (!security.getPolicy().allowHostBrowse) {
    res.status(403).json({ error: 'PC 端已禁用宿主机目录浏览，请在本地 /pair 管理页开启' });
    return;
  }
  try {
    const dirPath = typeof req.query.path === 'string' ? req.query.path : '';
    res.json(browseHostDirectories(dirPath));
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.post('/api/host/mkdir', auth.requireScope('config'), (req, res) => {
  const principal = (req as AuthenticatedRequest).principal!;
  if (!security.getPolicy().allowHostBrowse) {
    security.recordAudit({
      action: 'host_mkdir',
      deviceId: principal.deviceId,
      allowed: false,
    });
    res.status(403).json({ error: 'PC 端已禁用宿主机目录操作，请在本地 /pair 管理页开启' });
    return;
  }
  try {
    const parentPath = typeof req.body?.parentPath === 'string' ? req.body.parentPath : '';
    const name = typeof req.body?.name === 'string' ? req.body.name : '';
    const created = createHostDirectory(parentPath, name);
    security.recordAudit({
      action: 'host_mkdir',
      deviceId: principal.deviceId,
      workspace: created.path,
      allowed: true,
    });
    res.json({ ok: true, ...created });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/workspace/files', auth.requireScope('files'), async (req, res) => {
  const ac = new AbortController();
  const onAbort = () => {
    if (!res.writableEnded) ac.abort();
  };
  req.on('aborted', onAbort);
  res.on('close', onAbort);
  try {
    const wsArg =
      (typeof req.query.workspaceId === 'string' && req.query.workspaceId) ||
      (typeof req.query.workspace === 'string' && req.query.workspace) ||
      undefined;
    const ws = resolveWorkspaceFn(wsArg);
    const relPath = typeof req.query.path === 'string' ? req.query.path : '';
    const q = typeof req.query.q === 'string' ? req.query.q : '';
    const includeIgnored = req.query.showAll === '1' || req.query.showAll === 'true';
    const entries = q
      ? await searchWorkspaceFiles(ws.path, q, 60, { includeIgnored, signal: ac.signal })
      : listWorkspaceFiles(ws.path, relPath, { includeIgnored });
    if (ac.signal.aborted || res.writableEnded) return;
    res.json({ workspace: ws.path, workspaceId: ws.id, path: relPath, entries });
  } catch (err: unknown) {
    if (ac.signal.aborted || res.writableEnded || (err as Error)?.name === 'AbortError') return;
    res.status(400).json({ error: String((err as Error).message || err) });
  } finally {
    req.off('aborted', onAbort);
    res.off('close', onAbort);
  }
});

app.get('/api/workspace/file', auth.requireScope('files'), (req, res) => {
  try {
    const wsArg =
      (typeof req.query.workspaceId === 'string' && req.query.workspaceId) ||
      (typeof req.query.workspace === 'string' && req.query.workspace) ||
      undefined;
    const ws = resolveWorkspaceFn(wsArg);
    const relPath = String(req.query.path || '');
    const rawMax = typeof req.query.maxBytes === 'string' ? Number(req.query.maxBytes) : undefined;
    const maxBytes = Number.isFinite(rawMax) && rawMax! > 0 ? rawMax : undefined;
    res.json(readWorkspaceFile(ws.path, relPath, { maxBytes }));
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/workspace/file/info', auth.requireScope('files'), (req, res) => {
  try {
    const wsArg =
      (typeof req.query.workspaceId === 'string' && req.query.workspaceId) ||
      (typeof req.query.workspace === 'string' && req.query.workspace) ||
      undefined;
    const ws = resolveWorkspaceFn(wsArg);
    const relPath = String(req.query.path || '');
    const meta = inspectWorkspaceFile(ws.path, relPath);
    res.json({
      name: meta.name,
      path: meta.path,
      size: meta.size,
      modifiedAt: meta.modifiedAt,
      mimeType: meta.mimeType,
      extension: meta.extension,
      category: meta.category,
      isBinary: meta.isBinary,
    });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/workspace/file/raw', auth.requireScope('files'), async (req, res) => {
  let opened: Awaited<ReturnType<typeof openWorkspaceFileForStreaming>> | null = null;
  let handleClosed = false;
  let clientDisconnected = false;
  let activeReadStream: fs.ReadStream | null = null;
  const closeOpenedHandle = () => {
    if (handleClosed || !opened) return;
    handleClosed = true;
    void opened.handle.close().catch(() => {});
  };
  const onEarlyDisconnect = () => {
    clientDisconnected = true;
    if (activeReadStream && !activeReadStream.destroyed) {
      activeReadStream.destroy();
    }
    closeOpenedHandle();
  };
  const onResClose = () => {
    if (!res.writableFinished) {
      onEarlyDisconnect();
    }
  };
  req.once('aborted', onEarlyDisconnect);
  res.once('close', onResClose);
  let streamingStarted = false;

  try {
    const wsArg =
      (typeof req.query.workspaceId === 'string' && req.query.workspaceId) ||
      (typeof req.query.workspace === 'string' && req.query.workspace) ||
      undefined;
    const ws = resolveWorkspaceFn(wsArg);
    const relPath = String(req.query.path || '');
    opened = await openFileForStreamingFn(ws.path, relPath);
    if (clientDisconnected || res.destroyed || res.writableEnded || res.closed || req.destroyed || req.socket?.destroyed) {
      closeOpenedHandle();
      return;
    }
    const meta = opened.meta;
    const isDownload = req.query.download === '1' || req.query.download === 'true';

    res.setHeader('Content-Type', meta.mimeType);
    res.setHeader('Accept-Ranges', 'bytes');
    res.setHeader('X-Content-Type-Options', 'nosniff');
    res.setHeader('Last-Modified', new Date(meta.modifiedAt).toUTCString());
    res.setHeader('Content-Disposition', buildContentDisposition(meta.name, isDownload ? 'attachment' : 'inline'));

    const rangeHeader = typeof req.headers.range === 'string' ? req.headers.range : undefined;
    const parsedRange = parseByteRange(rangeHeader, meta.size);

    if (parsedRange.kind === 'invalid') {
      res.setHeader('Content-Range', `bytes */${meta.size}`);
      res.status(416).end();
      return;
    }

    if (meta.size === 0) {
      res.setHeader('Content-Length', '0');
      res.status(200).end();
      return;
    }

    let start = 0;
    let end = meta.size - 1;
    if (parsedRange.kind === 'valid') {
      start = parsedRange.start;
      end = parsedRange.end;
      res.status(206);
      res.setHeader('Content-Range', `bytes ${start}-${end}/${meta.size}`);
      res.setHeader('Content-Length', String(end - start + 1));
    } else {
      res.status(200);
      res.setHeader('Content-Length', String(meta.size));
    }

    if (req.method === 'HEAD') {
      res.end();
      return;
    }

    streamingStarted = true;
    const stream = opened.handle.createReadStream({ start, end, autoClose: false });
    activeReadStream = stream;
    stream.once('close', closeOpenedHandle);
    stream.once('end', () => {
      if (!stream.destroyed) stream.destroy();
      closeOpenedHandle();
    });
    stream.once('error', (streamErr) => {
      closeOpenedHandle();
      if (!res.headersSent) {
        res.status(500).json({ error: String(streamErr.message || streamErr) });
      } else {
        res.end();
      }
    });
    stream.pipe(res);
  } catch (err: unknown) {
    closeOpenedHandle();
    if (!res.headersSent && !res.destroyed) {
      res.status(400).json({ error: String((err as Error).message || err) });
    }
  } finally {
    req.off('aborted', onEarlyDisconnect);
    if (!streamingStarted) {
      res.off('close', onResClose);
      closeOpenedHandle();
    }
  }
});

app.get('/api/workspace/git', auth.requireScope('files'), async (req, res) => {
  try {
    const wsArg =
      (typeof req.query.workspaceId === 'string' && req.query.workspaceId) ||
      (typeof req.query.workspace === 'string' && req.query.workspace) ||
      undefined;
    const ws = resolveWorkspaceFn(wsArg);
    res.json(await getGitOverview(ws.path));
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.post('/api/workspace/terminal', auth.requireScope('terminal'), async (req, res) => {
  const principal = (req as AuthenticatedRequest).principal!;
  const command = String(req.body?.command || '').trim();
  const wsArg =
    (typeof req.body?.workspaceId === 'string' && req.body.workspaceId) ||
    (typeof req.body?.workspace === 'string' && req.body.workspace) ||
    undefined;

  if (!security.getPolicy().allowTerminal) {
    security.recordAudit({
      action: 'workspace_terminal',
      deviceId: principal.deviceId,
      deviceName: principal.deviceName,
      detail: command,
      allowed: false,
    });
    res.status(403).json({
      error: 'PC 端默认已关闭远程终端执行。如需启用，请在电脑本地打开 /pair 管理页开启「允许手机端执行终端命令」。',
    });
    return;
  }

  if (!command) {
    res.status(400).json({ error: 'Command is required' });
    return;
  }

  try {
    const ws = resolveWorkspaceFn(wsArg);
    security.recordAudit({
      action: 'workspace_terminal',
      deviceId: principal.deviceId,
      deviceName: principal.deviceName,
      workspace: ws.path,
      detail: command,
      allowed: true,
    });
    res.json(await runQuickCommand(ws.path, command));
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

// ---------- WebSocket Real-Time Streaming ----------

const WS_SOFT_BACKPRESSURE_BYTES = 512 * 1024;
const WS_HARD_BACKPRESSURE_BYTES = 4 * 1024 * 1024;

function attachWebSocket(server: http.Server): WebSocketServer {
  const wss = new WebSocketServer({ server, path: '/ws', maxPayload: 1024 * 1024 });
  const aliveMap = new WeakMap<WebSocket, boolean>();
  activeWsServers.push(wss);

  const sendJson = (ws: WebSocket, payload: Record<string, unknown>) => {
    if (ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(payload));
    }
  };

  wss.on('connection', (ws, req) => {
    ws.on('error', (err) => {
      console.warn('[WS] Socket error:', err?.message || err);
      wsPrincipalMap.delete(ws);
      if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) {
        try {
          ws.terminate();
        } catch {
          // ignore
        }
      }
    });

    const authHeader = req.headers.authorization;
    const bearer = authHeader?.startsWith('Bearer ') ? authHeader.slice(7).trim() : undefined;
    const principal = auth.authenticateToken(bearer);

    if (!principal) {
      ws.close(4001, 'Unauthorized');
      return;
    }

    aliveMap.set(ws, true);
    wsPrincipalMap.set(ws, principal);
    bindPeerIdentityAsync(principal, req);
    ws.on('pong', () => {
      aliveMap.set(ws, true);
    });
    ws.on('close', () => {
      wsPrincipalMap.delete(ws);
    });

    const canChat = auth.hasScope(principal, 'chat');
    sendJson(ws, {
      type: 'connected',
      activeRuns: canChat ? runner.getActiveRuns() : [],
      timestamp: new Date().toISOString(),
    });

    ws.on('message', (raw) => {
      try {
        const parsed = parseWsClientFrame(raw.toString('utf8'));
        if (!parsed.ok) {
          sendJson(ws, {
            type: 'error',
            error: parsed.error,
            timestamp: new Date().toISOString(),
          });
          return;
        }
        const msg = parsed.value;

        const clientPrincipal = wsPrincipalMap.get(ws);
        if (!clientPrincipal) {
          ws.close(4001, 'Unauthorized');
          return;
        }

        if (msg.type === 'ping') {
          aliveMap.set(ws, true);
          sendJson(ws, { type: 'pong', ts: msg.ts ?? Date.now() });
          return;
        }

        if (msg.type === 'send_prompt') {
          const reqRunId = typeof msg.runId === 'string' ? msg.runId : '';
          if (!auth.hasScope(clientPrincipal, 'chat')) {
            sendJson(ws, {
              type: 'run_ack',
              runId: reqRunId,
              accepted: false,
              error: 'Current device lacks chat scope',
              timestamp: new Date().toISOString(),
            });
            return;
          }
          try {
            const result = executePromptRequest(msg, clientPrincipal);
            sendJson(ws, {
              type: 'run_ack',
              runId: result.runId,
              accepted: true,
              deduplicated: result.deduplicated,
              state: result.status,
              timestamp: new Date().toISOString(),
            });
          } catch (err: unknown) {
            sendJson(ws, {
              type: 'run_ack',
              runId: reqRunId,
              accepted: false,
              error: String((err as Error).message || err),
              timestamp: new Date().toISOString(),
            });
          }
          return;
        }

        if (msg.type === 'abort') {
          const reqRunId = typeof msg.runId === 'string' ? msg.runId.trim() : '';
          if (!auth.hasScope(clientPrincipal, 'chat')) {
            sendJson(ws, {
              type: 'abort_ack',
              runId: reqRunId,
              ok: false,
              accepted: false,
              error: 'Current device lacks chat scope',
              timestamp: new Date().toISOString(),
            });
            return;
          }
          if (!reqRunId) {
            sendJson(ws, {
              type: 'abort_ack',
              runId: '',
              ok: false,
              accepted: false,
              error: 'runId is required',
              timestamp: new Date().toISOString(),
            });
            return;
          }
          const ok = runner.abortRun(reqRunId);
          sendJson(ws, {
            type: 'abort_ack',
            runId: reqRunId,
            ok,
            accepted: ok,
            timestamp: new Date().toISOString(),
          });
          return;
        }

        sendJson(ws, {
          type: 'error',
          error: `Unsupported message type: ${msg.type}`,
          timestamp: new Date().toISOString(),
        });
      } catch (err: unknown) {
        sendJson(ws, {
          type: 'error',
          error: String((err as Error).message || err || 'Invalid WebSocket message'),
          timestamp: new Date().toISOString(),
        });
      }
    });
  });

  // Keep WebSocket alive across Cloudflare edge proxies (which drop idle sockets ~100s)
  const heartbeat = setInterval(() => {
    for (const client of wss.clients) {
      if (aliveMap.get(client) === false) {
        client.terminate();
        continue;
      }
      aliveMap.set(client, false);
      if (client.readyState === WebSocket.OPEN) {
        client.ping();
      }
    }
  }, 25_000);
  heartbeat.unref();

  const onStream = (ev: StreamEvent) => {
    const payload = JSON.stringify(ev);
    const isCoalescableDelta = ev.type === 'text_delta' || ev.type === 'thought_delta';
    for (const client of wss.clients) {
      if (client.readyState !== WebSocket.OPEN) continue;
      const clientPrincipal = wsPrincipalMap.get(client);
      if (!clientPrincipal || !auth.hasScope(clientPrincipal, 'chat')) {
        continue;
      }
      if (client.bufferedAmount > WS_HARD_BACKPRESSURE_BYTES) {
        client.terminate();
        continue;
      }
      if (isCoalescableDelta && client.bufferedAmount > WS_SOFT_BACKPRESSURE_BYTES) {
        // Drop intermediate delta frame under backpressure; client will notice seq gap and resync snapshot
        continue;
      }
      client.send(payload);
    }
  };
  runner.on('stream', onStream);

  wss.on('close', () => {
    clearInterval(heartbeat);
    runner.off('stream', onStream);
    const idx = activeWsServers.indexOf(wss);
    if (idx >= 0) activeWsServers.splice(idx, 1);
  });

  return wss;
}

return {
  port: PORT,
  app,
  auth,
  security,
  runner,
  cloudflared,
  pairCsrfToken: PAIR_CSRF_TOKEN,
  attachWebSocket,
  activeWsServers,
  setBoundAddresses: (addrs: string[]) => {
    activeBoundAddresses = addrs;
  },
  setShutdownHandler: (fn: () => void) => {
    requestGracefulShutdown = fn;
  },
  buildPairingQrPayload,
};
}

// ---------- Startup: Bind Localhost + Tailscale, Optional Cloudflared Tunnel ----------

async function start() {
  if (cli.help) {
    printCliHelp();
    return;
  }

  if (cli.installCloudflared) {
    console.log('[Antigravity Bridge] Downloading official cloudflared binary...');
    const res = await installCloudflaredBinary();
    console.log(`[Antigravity Bridge] Installed cloudflared (${res.version}) at: ${res.binaryPath}`);
    return;
  }

  const runtime = createBridgeRuntime();
  const { app, auth, security, runner, cloudflared, attachWebSocket, buildPairingQrPayload, port: PORT } = runtime;

  const ts = await getTailscaleInfo();
  const bindHosts: string[] = ['127.0.0.1'];
  if (ts.selfIp && !bindHosts.includes(ts.selfIp)) {
    bindHosts.push(ts.selfIp);
  }
  if (process.env.AGY_BRIDGE_HOST && !bindHosts.includes(process.env.AGY_BRIDGE_HOST)) {
    bindHosts.push(process.env.AGY_BRIDGE_HOST);
  }

  const servers: http.Server[] = [];
  const wsServers: WebSocketServer[] = [];
  const boundAddresses: string[] = [];
  for (const host of bindHosts) {
    const server = http.createServer(app);
    const wss = attachWebSocket(server);
    await new Promise<void>((resolve, reject) => {
      server.once('error', reject);
      server.listen(PORT, host, () => resolve());
    });
    servers.push(server);
    wsServers.push(wss);
    boundAddresses.push(`${host}:${PORT}`);
  }
  runtime.setBoundAddresses(boundAddresses);

  let startupBannerPrinted = false;
  let lastLoggedTunnelUrl: string | null = null;

  cloudflared.on('url', async (url: string) => {
    if (!startupBannerPrinted || url === lastLoggedTunnelUrl) return;
    lastLoggedTunnelUrl = url;
    console.log(`\n[Cloudflared] Tunnel URL ready: ${url}`);
    console.log(`[Cloudflared] Open http://127.0.0.1:${PORT}/pair or scan QR below:\n`);
    try {
      const payload = JSON.stringify(buildPairingQrPayload(ts, cloudflared.getInfo(), 'auto'));
      console.log(await QRCode.toString(payload, { type: 'terminal', small: true }));
    } catch {
      // ignore terminal QR error
    }
  });

  const cf = await cloudflared.startIfEnabled(10_000);
  if (cf.publicUrl) {
    lastLoggedTunnelUrl = cf.publicUrl;
  }

  const pairing = auth.getActivePairingCode();
  const qrPayloadObj = buildPairingQrPayload(ts, cf, 'auto');
  const qrPayload = JSON.stringify(qrPayloadObj);
  const policy = security.getPolicy();

  console.log('\n==============================================================');
  console.log('  ANTIGRAVITY REMOTE — PC BRIDGE (TAILSCALE + CLOUDFLARED)');
  console.log('==============================================================');
  console.log(`  Host Name    : ${ts.selfHostName || os.hostname()}`);
  console.log(`  Tailscale IP : ${ts.selfIp ?? 'Not detected'}`);
  console.log(
    `  Cloudflared  : ${
      cf.publicUrl
        ? `${cf.publicUrl} (${cf.state})`
        : cf.enabled
          ? `${cf.state}${cf.lastError ? ` — ${cf.lastError}` : ''}`
          : cf.installed
            ? 'Disabled (pass --cloudflared or open /pair to enable)'
            : 'Not installed (run --install-cloudflared or open /pair)'
    }`
  );
  console.log(`  Bound Addrs  : ${bindHosts.map((h) => `${h}:${PORT}`).join(', ')}`);
  console.log(`  Pairing Page : http://127.0.0.1:${PORT}/pair`);
  console.log(`  6-Digit Code : ${pairing.code} (one-time)`);
  console.log(
    `  Security     : terminal=${policy.allowTerminal ? 'ON' : 'OFF'}, skipPermissions=${policy.allowSkipPermissions ? 'ON' : 'OFF'}`
  );
  console.log('==============================================================\n');
  startupBannerPrinted = true;

  // Warm up live quota cache asynchronously from `agy --print=/usage` without delaying startup.
  void getQuotaSummaryLive({ forceRefresh: true }).catch(() => {});

  try {
    const asciiQr = await QRCode.toString(qrPayload, { type: 'terminal', small: true });
    console.log(asciiQr);
  } catch {
    // ignore terminal QR error
  }

  let shuttingDown = false;
  const shutdown = async () => {
    if (shuttingDown) return;
    shuttingDown = true;

    const forceExitTimer = setTimeout(() => {
      console.error('[Antigravity Bridge] Graceful shutdown timed out; forcing exit.');
      process.exit(1);
    }, 5_000);
    forceExitTimer.unref();

    try {
      runner.abortAllRuns();

      for (const wss of wsServers) {
        for (const client of wss.clients) {
          try {
            client.close(1001, 'Server shutting down');
          } catch {
            // ignore
          }
        }
      }

      await Promise.all([
        cloudflared.stop(false),
        ...wsServers.map(
          (wss) =>
            new Promise<void>((resolve) => {
              wss.close(() => resolve());
            })
        ),
        ...servers.map(
          (s) =>
            new Promise<void>((resolve) => {
              s.close(() => resolve());
              s.closeAllConnections?.();
            })
        ),
      ]);
    } finally {
      clearTimeout(forceExitTimer);
      process.exit(0);
    }
  };

  runtime.setShutdownHandler(() => void shutdown());
  process.once('SIGINT', () => void shutdown());
  process.once('SIGTERM', () => void shutdown());
}

function isMainEntry(): boolean {
  const entry = process.argv[1];
  if (!entry) return false;
  try {
    const selfPath = fs.realpathSync(fileURLToPath(import.meta.url));
    const argPath = fs.realpathSync(path.resolve(entry));
    return process.platform === 'win32'
      ? selfPath.toLowerCase() === argPath.toLowerCase()
      : selfPath === argPath;
  } catch {
    return false;
  }
}

if (isMainEntry()) {
  start().catch((err) => {
    console.error('Fatal startup error:', err);
    process.exit(1);
  });
}
