import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import type { Request, Response, NextFunction } from 'express';

export type PermissionScope = 'chat' | 'files' | 'config' | 'terminal';

export const DEFAULT_DEVICE_SCOPES: PermissionScope[] = ['chat', 'files', 'config', 'terminal'];

export interface TrustedPeerBinding {
  tailscalePeerId?: string;
  tailscaleIps?: string[];
  tailscaleHostName?: string;
}

export interface DeviceCredentialRecord {
  id: string;
  name: string;
  tokenHash: string;
  scopes: PermissionScope[];
  createdAt: string;
  lastUsedAt?: string;
  revoked?: boolean;
  clientId?: string;
  tailscalePeerId?: string;
  tailscaleIps?: string[];
  tailscaleHostName?: string;
}

export interface DeviceCredentialSummary {
  id: string;
  name: string;
  scopes: PermissionScope[];
  createdAt: string;
  lastUsedAt?: string;
  clientId?: string;
  tailscaleHostName?: string;
  tailscaleIp?: string;
}

export interface AuthenticatedPrincipal {
  deviceId: string;
  deviceName: string;
  scopes: PermissionScope[];
  isLegacy: boolean;
}

export interface AuthState {
  machineId?: string;
  token?: string;
  createdAt: string;
  devices?: DeviceCredentialRecord[];
  revokedLegacyTokenHashes?: string[];
}

export interface PairingCode {
  code: string;
  expiresAt: number;
}

export interface PairingRateLimitStatus {
  allowed: boolean;
  retryAfterSec: number;
}

interface PairingAttemptRecord {
  failures: number;
  windowStartedAt: number;
  lockedUntil: number;
  lastSeenAt: number;
}

export interface AuthenticatedRequest extends Request {
  principal?: AuthenticatedPrincipal;
}

const DEFAULT_STATE_DIR = path.join(os.homedir(), '.antigravity-remote');
const PAIR_WINDOW_MS = 5 * 60 * 1000;
const PAIR_MAX_ATTEMPTS = 5;
const PAIR_LOCK_SHORT_MS = 60 * 1000;
const PAIR_LOCK_LONG_MS = 5 * 60 * 1000;
const MAX_RATE_LIMIT_ENTRIES = 1024;
const SIX_ASCII_DIGITS_RE = /^\d{6}$/;
const SAFE_CLIENT_ID_RE = /^[a-zA-Z0-9._-]{8,128}$/;

function sanitizeClientId(raw: unknown): string | undefined {
  if (typeof raw !== 'string') return undefined;
  const trimmed = raw.trim();
  return SAFE_CLIENT_ID_RE.test(trimmed) ? trimmed : undefined;
}

function normalizePeerIp(raw: string): string {
  const clean = raw.trim().toLowerCase().replace(/^\[|\]$/g, '');
  return clean.startsWith('::ffff:') ? clean.slice(7) : clean;
}

function normalizePeerBinding(peer: TrustedPeerBinding | null | undefined): TrustedPeerBinding | undefined {
  if (!peer || typeof peer !== 'object') return undefined;
  const tailscalePeerId =
    typeof peer.tailscalePeerId === 'string' && peer.tailscalePeerId.trim()
      ? peer.tailscalePeerId.trim().slice(0, 128)
      : undefined;
  const tailscaleHostName =
    typeof peer.tailscaleHostName === 'string' && peer.tailscaleHostName.trim()
      ? peer.tailscaleHostName.trim().slice(0, 128)
      : undefined;
  const tailscaleIps = Array.isArray(peer.tailscaleIps)
    ? Array.from(
        new Set(
          peer.tailscaleIps
            .filter((ip): ip is string => typeof ip === 'string')
            .map(normalizePeerIp)
            .filter(Boolean)
        )
      ).slice(0, 8)
    : undefined;
  if (!tailscalePeerId && (!tailscaleIps || tailscaleIps.length === 0)) {
    return undefined;
  }
  return {
    ...(tailscalePeerId ? { tailscalePeerId } : {}),
    ...(tailscaleIps && tailscaleIps.length > 0 ? { tailscaleIps } : {}),
    ...(tailscaleHostName ? { tailscaleHostName } : {}),
  };
}

function peerMatchesRecord(record: DeviceCredentialRecord, peer: TrustedPeerBinding): boolean {
  if (peer.tailscalePeerId && record.tailscalePeerId) {
    return record.tailscalePeerId === peer.tailscalePeerId;
  }
  if (peer.tailscaleIps && peer.tailscaleIps.length > 0 && record.tailscaleIps && record.tailscaleIps.length > 0) {
    const recSet = new Set(record.tailscaleIps.map(normalizePeerIp));
    return peer.tailscaleIps.some((ip) => recSet.has(normalizePeerIp(ip)));
  }
  return false;
}

function arraysEqual(a: string[] | undefined, b: string[] | undefined): boolean {
  if (a === b) return true;
  if (!a || !b || a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

function sha256Hex(raw: string): string {
  return crypto.createHash('sha256').update(raw, 'utf8').digest('hex');
}

function timingSafeStringEqual(a: string, b: string): boolean {
  const bufA = Buffer.from(a, 'utf8');
  const bufB = Buffer.from(b, 'utf8');
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

export type AuthRevocationEvent =
  | { kind: 'device'; deviceId: string }
  | { kind: 'legacy' };

export class AuthManager {
  private readonly stateDir: string;
  private readonly authFile: string;
  private machineId: string = `brg-${crypto.randomBytes(8).toString('hex')}`;
  private legacyToken: string | null = null;
  private devices: DeviceCredentialRecord[] = [];
  private revokedLegacyTokenHashes = new Set<string>();
  private createdAt: string = new Date().toISOString();
  private pairing: PairingCode;
  private pairingAttempts = new Map<string, PairingAttemptRecord>();
  private consecutiveGlobalFailures = 0;
  private revocationListeners = new Set<(event: AuthRevocationEvent) => void>();
  private storeLoadFailed = false;

  constructor(options: { stateDir?: string; legacyEnvToken?: string } = {}) {
    this.stateDir = options.stateDir ?? DEFAULT_STATE_DIR;
    this.authFile = path.join(this.stateDir, 'bridge-auth.json');
    fs.mkdirSync(this.stateDir, { recursive: true });
    this.loadState(options.legacyEnvToken ?? process.env.AGY_BRIDGE_TOKEN);
    this.pairing = this.generatePairingCode();
  }

  public getMachineId(): string {
    return this.machineId;
  }

  public onRevoked(listener: (event: AuthRevocationEvent) => void): () => void {
    this.revocationListeners.add(listener);
    return () => {
      this.revocationListeners.delete(listener);
    };
  }

  private emitRevoked(event: AuthRevocationEvent): void {
    for (const listener of this.revocationListeners) {
      try {
        listener(event);
      } catch {
        // ignore listener failures
      }
    }
  }

  private loadState(envToken: string | undefined): void {
    const cleanEnv = envToken?.trim();
    let persistedToken: string | undefined;
    let rawContent: string | null = null;

    try {
      rawContent = fs.readFileSync(this.authFile, 'utf8');
    } catch (err: unknown) {
      const code = (err as NodeJS.ErrnoException)?.code;
      if (code !== 'ENOENT') {
        console.error(`[AuthManager] Failed to read ${this.authFile}; refusing env token fallback:`, err);
        this.storeLoadFailed = true;
        this.devices = [];
        this.legacyToken = null;
        this.revokedLegacyTokenHashes.clear();
        return;
      }
    }

    if (rawContent !== null) {
      try {
        const parsed = JSON.parse(rawContent) as unknown;
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
          throw new Error('Auth state JSON is not an object');
        }
        const stateObj = parsed as AuthState;
        if (typeof stateObj.machineId === 'string' && /^[a-zA-Z0-9._-]{8,128}$/.test(stateObj.machineId.trim())) {
          this.machineId = stateObj.machineId.trim();
        }
        if (typeof stateObj.createdAt === 'string' && stateObj.createdAt) {
          this.createdAt = stateObj.createdAt;
        }
        if (stateObj.revokedLegacyTokenHashes !== undefined) {
          if (!Array.isArray(stateObj.revokedLegacyTokenHashes)) {
            throw new Error('Malformed revokedLegacyTokenHashes in auth store');
          }
          for (const h of stateObj.revokedLegacyTokenHashes) {
            if (typeof h !== 'string' || !/^[0-9a-f]{64}$/i.test(h)) {
              throw new Error('Malformed hash entry in revokedLegacyTokenHashes');
            }
            this.revokedLegacyTokenHashes.add(h.toLowerCase());
          }
        }
        if (typeof stateObj.token === 'string' && stateObj.token.length >= 24) {
          persistedToken = stateObj.token;
        }
        if (Array.isArray(stateObj.devices)) {
          this.devices = stateObj.devices
            .filter(
              (d): d is DeviceCredentialRecord =>
                Boolean(d) &&
                typeof d.id === 'string' &&
                typeof d.tokenHash === 'string' &&
                d.tokenHash.length === 64
            )
            .map((d) => {
              const cleanClientId = sanitizeClientId(d.clientId);
              const cleanPeer = normalizePeerBinding({
                tailscalePeerId: d.tailscalePeerId,
                tailscaleIps: d.tailscaleIps,
                tailscaleHostName: d.tailscaleHostName,
              });
              return {
                id: d.id,
                name: typeof d.name === 'string' && d.name.trim() ? d.name.trim().slice(0, 64) : 'Android Device',
                tokenHash: d.tokenHash,
                scopes: Array.isArray(d.scopes) ? Array.from(new Set(d.scopes)) : [...DEFAULT_DEVICE_SCOPES],
                createdAt: typeof d.createdAt === 'string' && d.createdAt ? d.createdAt : this.createdAt,
                ...(typeof d.lastUsedAt === 'string' && d.lastUsedAt ? { lastUsedAt: d.lastUsedAt } : {}),
                ...(d.revoked ? { revoked: true } : {}),
                ...(cleanClientId ? { clientId: cleanClientId } : {}),
                ...(cleanPeer?.tailscalePeerId ? { tailscalePeerId: cleanPeer.tailscalePeerId } : {}),
                ...(cleanPeer?.tailscaleIps ? { tailscaleIps: cleanPeer.tailscaleIps } : {}),
                ...(cleanPeer?.tailscaleHostName ? { tailscaleHostName: cleanPeer.tailscaleHostName } : {}),
              };
            });
        }
      } catch (err: unknown) {
        console.error(`[AuthManager] Corrupted ${this.authFile}; refusing env token fallback:`, err);
        this.storeLoadFailed = true;
        this.devices = [];
        this.legacyToken = null;
        this.revokedLegacyTokenHashes.clear();
        return;
      }
    }

    if (cleanEnv && cleanEnv.length >= 16) {
      const envHash = sha256Hex(cleanEnv);
      if (!this.revokedLegacyTokenHashes.has(envHash)) {
        this.legacyToken = cleanEnv;
      }
    } else if (persistedToken && !this.revokedLegacyTokenHashes.has(sha256Hex(persistedToken))) {
      this.legacyToken = persistedToken;
    }

    this.persist();
  }

  private buildState(overrides: {
    legacyToken?: string | null;
    devices?: DeviceCredentialRecord[];
    revokedLegacyTokenHashes?: Set<string>;
  } = {}): AuthState {
    const legacy = overrides.legacyToken !== undefined ? overrides.legacyToken : this.legacyToken;
    const devices = overrides.devices ?? this.devices;
    const revokedSet = overrides.revokedLegacyTokenHashes ?? this.revokedLegacyTokenHashes;
    return {
      machineId: this.machineId,
      ...(legacy ? { token: legacy } : {}),
      createdAt: this.createdAt,
      devices,
      ...(revokedSet.size > 0
        ? { revokedLegacyTokenHashes: Array.from(revokedSet) }
        : {}),
    };
  }

  private persistState(state: AuthState): void {
    if (this.storeLoadFailed) {
      throw new Error(
        `Refusing to overwrite corrupted auth store at ${this.authFile}; inspect or remove it manually before mutating credentials`
      );
    }
    fs.mkdirSync(this.stateDir, { recursive: true });
    const tmpFile = path.join(
      this.stateDir,
      `.bridge-auth.${process.pid}.${crypto.randomBytes(6).toString('hex')}.tmp`
    );
    try {
      fs.writeFileSync(tmpFile, JSON.stringify(state, null, 2) + '\n', {
        encoding: 'utf8',
        mode: 0o600,
      });
      fs.renameSync(tmpFile, this.authFile);
    } catch (err) {
      try {
        if (fs.existsSync(tmpFile)) fs.unlinkSync(tmpFile);
      } catch {
        // ignore cleanup error
      }
      throw err;
    }
  }

  private persist(): void {
    this.persistState(this.buildState());
  }

  /**
   * Issues a unique, individually revocable credential for a paired device.
   * When an active device with the same clientId or verified Tailscale peer already exists,
   * updates it in place instead of creating duplicate device records.
   */
  public issueDeviceToken(
    deviceName = 'Android Device',
    scopes: PermissionScope[] = [...DEFAULT_DEVICE_SCOPES],
    options: { clientId?: string; peer?: TrustedPeerBinding | null } = {}
  ): { deviceId: string; token: string; scopes: PermissionScope[] } {
    const token = `agy_${crypto.randomBytes(24).toString('base64url')}`;
    const safeName = deviceName.trim().slice(0, 64) || 'Android Device';
    const cleanClientId = sanitizeClientId(options.clientId);
    const cleanPeer = normalizePeerBinding(options.peer);
    const nowIso = new Date().toISOString();
    const dedupScopes = Array.from(new Set(scopes));

    let existingIdx = -1;
    if (cleanClientId) {
      existingIdx = this.devices.findIndex((d) => !d.revoked && d.clientId === cleanClientId);
    }
    if (existingIdx < 0 && cleanPeer) {
      existingIdx = this.devices.findIndex((d) => !d.revoked && peerMatchesRecord(d, cleanPeer));
    }

    if (existingIdx >= 0) {
      const existing = this.devices[existingIdx];
      const mergedIps = Array.from(
        new Set([...(cleanPeer?.tailscaleIps ?? []), ...(existing.tailscaleIps ?? [])])
      ).slice(0, 8);
      const updatedRecord: DeviceCredentialRecord = {
        ...existing,
        name: safeName,
        tokenHash: sha256Hex(token),
        scopes: dedupScopes,
        lastUsedAt: nowIso,
        ...(cleanClientId ? { clientId: cleanClientId } : {}),
        ...(cleanPeer?.tailscalePeerId ? { tailscalePeerId: cleanPeer.tailscalePeerId } : {}),
        ...(mergedIps.length > 0 ? { tailscaleIps: mergedIps } : {}),
        ...(cleanPeer?.tailscaleHostName ? { tailscaleHostName: cleanPeer.tailscaleHostName } : {}),
      };
      const nextDevices = this.devices.map((d, i) => (i === existingIdx ? updatedRecord : d));
      this.persistState(this.buildState({ devices: nextDevices }));
      this.devices = nextDevices;
      return { deviceId: updatedRecord.id, token, scopes: updatedRecord.scopes };
    }

    const deviceId = `dev-${crypto.randomBytes(6).toString('hex')}`;
    const record: DeviceCredentialRecord = {
      id: deviceId,
      name: safeName,
      tokenHash: sha256Hex(token),
      scopes: dedupScopes,
      createdAt: nowIso,
      lastUsedAt: nowIso,
      ...(cleanClientId ? { clientId: cleanClientId } : {}),
      ...(cleanPeer?.tailscalePeerId ? { tailscalePeerId: cleanPeer.tailscalePeerId } : {}),
      ...(cleanPeer?.tailscaleIps ? { tailscaleIps: cleanPeer.tailscaleIps } : {}),
      ...(cleanPeer?.tailscaleHostName ? { tailscaleHostName: cleanPeer.tailscaleHostName } : {}),
    };
    const nextDevices = [...this.devices, record];
    this.persistState(this.buildState({ devices: nextDevices }));
    this.devices = nextDevices;
    return { deviceId, token, scopes: record.scopes };
  }

  /**
   * Associates verified client/Tailscale machine identity with an active paired device so that
   * future reconnects from this machine do not require entering a new 6-digit pairing code.
   */
  public recordDeviceIdentity(
    deviceId: string,
    identity: { deviceName?: string; clientId?: string; peer?: TrustedPeerBinding | null },
    options: { silent?: boolean } = {}
  ): boolean {
    const idx = this.devices.findIndex((d) => d.id === deviceId && !d.revoked);
    if (idx < 0) return false;
    const current = this.devices[idx];
    const cleanClientId = sanitizeClientId(identity.clientId);
    const cleanPeer = normalizePeerBinding(identity.peer);
    const safeName =
      typeof identity.deviceName === 'string' && identity.deviceName.trim()
        ? identity.deviceName.trim().slice(0, 64)
        : undefined;

    const nextClientId = cleanClientId ?? current.clientId;
    const nextPeerId = cleanPeer?.tailscalePeerId ?? current.tailscalePeerId;
    const nextHostName = cleanPeer?.tailscaleHostName ?? current.tailscaleHostName;
    const nextIps = cleanPeer?.tailscaleIps
      ? Array.from(new Set([...cleanPeer.tailscaleIps, ...(current.tailscaleIps ?? [])])).slice(0, 8)
      : current.tailscaleIps;
    const nextName = safeName && safeName !== 'Android Device' ? safeName : current.name;

    const changed =
      nextClientId !== current.clientId ||
      nextPeerId !== current.tailscalePeerId ||
      nextHostName !== current.tailscaleHostName ||
      !arraysEqual(nextIps, current.tailscaleIps) ||
      nextName !== current.name;

    if (!changed) return false;

    const updatedRecord: DeviceCredentialRecord = {
      ...current,
      name: nextName,
      lastUsedAt: new Date().toISOString(),
      ...(nextClientId ? { clientId: nextClientId } : {}),
      ...(nextPeerId ? { tailscalePeerId: nextPeerId } : {}),
      ...(nextIps && nextIps.length > 0 ? { tailscaleIps: nextIps } : {}),
      ...(nextHostName ? { tailscaleHostName: nextHostName } : {}),
    };
    const nextDevices = this.devices.map((d, i) => (i === idx ? updatedRecord : d));
    try {
      this.persistState(this.buildState({ devices: nextDevices }));
      this.devices = nextDevices;
      return true;
    } catch (err) {
      if (options.silent) return false;
      throw err;
    }
  }

  /**
   * Re-issues a fresh device token for a previously authenticated & non-revoked Tailscale machine
   * without requiring a new 6-digit pairing code.
   */
  public reissueTrustedPeerToken(options: {
    peer: TrustedPeerBinding | null | undefined;
    clientId?: string;
    deviceName?: string;
  }): { deviceId: string; deviceName: string; token: string; scopes: PermissionScope[] } | null {
    const cleanPeer = normalizePeerBinding(options.peer);
    if (!cleanPeer) return null;

    const activeMatches = this.devices
      .map((record, index) => ({ record, index }))
      .filter(({ record }) => !record.revoked && peerMatchesRecord(record, cleanPeer));

    if (activeMatches.length === 0) return null;

    // Prefer exact Tailscale peer ID match, then most recently active device
    activeMatches.sort((a, b) => {
      const exactA = cleanPeer.tailscalePeerId && a.record.tailscalePeerId === cleanPeer.tailscalePeerId ? 1 : 0;
      const exactB = cleanPeer.tailscalePeerId && b.record.tailscalePeerId === cleanPeer.tailscalePeerId ? 1 : 0;
      if (exactA !== exactB) return exactB - exactA;
      const timeA = Date.parse(a.record.lastUsedAt || a.record.createdAt) || 0;
      const timeB = Date.parse(b.record.lastUsedAt || b.record.createdAt) || 0;
      return timeB - timeA;
    });

    const { record: existing, index: idx } = activeMatches[0];
    const token = `agy_${crypto.randomBytes(24).toString('base64url')}`;
    const cleanClientId = sanitizeClientId(options.clientId) ?? existing.clientId;
    const safeName =
      typeof options.deviceName === 'string' && options.deviceName.trim()
        ? options.deviceName.trim().slice(0, 64)
        : existing.name;
    const mergedIps = Array.from(
      new Set([...(cleanPeer.tailscaleIps ?? []), ...(existing.tailscaleIps ?? [])])
    ).slice(0, 8);

    const updatedRecord: DeviceCredentialRecord = {
      ...existing,
      name: safeName || existing.name,
      tokenHash: sha256Hex(token),
      lastUsedAt: new Date().toISOString(),
      ...(cleanClientId ? { clientId: cleanClientId } : {}),
      ...(cleanPeer.tailscalePeerId ? { tailscalePeerId: cleanPeer.tailscalePeerId } : {}),
      ...(mergedIps.length > 0 ? { tailscaleIps: mergedIps } : {}),
      ...(cleanPeer.tailscaleHostName ? { tailscaleHostName: cleanPeer.tailscaleHostName } : {}),
    };
    const nextDevices = this.devices.map((d, i) => (i === idx ? updatedRecord : d));
    this.persistState(this.buildState({ devices: nextDevices }));
    this.devices = nextDevices;
    return {
      deviceId: updatedRecord.id,
      deviceName: updatedRecord.name,
      token,
      scopes: [...updatedRecord.scopes],
    };
  }

  public listDevices(): DeviceCredentialSummary[] {
    return this.devices
      .filter((d) => !d.revoked)
      .map((d) => ({
        id: d.id,
        name: d.name,
        scopes: [...d.scopes],
        createdAt: d.createdAt,
        lastUsedAt: d.lastUsedAt,
        ...(d.clientId ? { clientId: d.clientId } : {}),
        ...(d.tailscaleHostName ? { tailscaleHostName: d.tailscaleHostName } : {}),
        ...(d.tailscaleIps?.[0] ? { tailscaleIp: d.tailscaleIps[0] } : {}),
      }));
  }

  public revokeDevice(deviceId: string): boolean {
    const idx = this.devices.findIndex((d) => d.id === deviceId && !d.revoked);
    if (idx < 0) return false;
    const nextDevices = this.devices.map((d, i) => (i === idx ? { ...d, revoked: true } : d));
    this.persistState(this.buildState({ devices: nextDevices }));
    this.devices = nextDevices;
    this.emitRevoked({ kind: 'device', deviceId });
    return true;
  }

  public revokeLegacyToken(): boolean {
    const hadToken = Boolean(this.legacyToken);
    const nextRevoked = new Set(this.revokedLegacyTokenHashes);
    if (this.legacyToken) {
      nextRevoked.add(sha256Hex(this.legacyToken));
    }
    this.persistState(this.buildState({ legacyToken: null, revokedLegacyTokenHashes: nextRevoked }));
    this.revokedLegacyTokenHashes = nextRevoked;
    this.legacyToken = null;
    if (hadToken) {
      this.emitRevoked({ kind: 'legacy' });
    }
    return hadToken;
  }

  public hasLegacyToken(): boolean {
    return Boolean(this.legacyToken);
  }

  public generatePairingCode(ttlMs = 10 * 60 * 1000): PairingCode {
    const num = crypto.randomInt(0, 1_000_000);
    const code = String(num).padStart(6, '0');
    this.pairing = {
      code,
      expiresAt: Date.now() + ttlMs,
    };
    this.consecutiveGlobalFailures = 0;
    return this.pairing;
  }

  public getActivePairingCode(): PairingCode {
    if (Date.now() > this.pairing.expiresAt) {
      return this.generatePairingCode();
    }
    return this.pairing;
  }

  private pruneRateLimitEntries(now: number): void {
    for (const [key, rec] of this.pairingAttempts.entries()) {
      const expiredLock = rec.lockedUntil <= now;
      const expiredWindow = now - rec.windowStartedAt > PAIR_WINDOW_MS;
      if (expiredLock && expiredWindow) {
        this.pairingAttempts.delete(key);
      }
    }
    if (this.pairingAttempts.size > MAX_RATE_LIMIT_ENTRIES) {
      const overflow = this.pairingAttempts.size - MAX_RATE_LIMIT_ENTRIES;
      const keys = Array.from(this.pairingAttempts.keys());
      for (let i = 0; i < overflow; i += 1) {
        this.pairingAttempts.delete(keys[i]);
      }
    }
  }

  public checkPairingRateLimit(clientKey: string): PairingRateLimitStatus {
    const now = Date.now();
    this.pruneRateLimitEntries(now);
    const rec = this.pairingAttempts.get(clientKey);
    if (!rec) return { allowed: true, retryAfterSec: 0 };
    if (rec.lockedUntil > now) {
      return {
        allowed: false,
        retryAfterSec: Math.max(1, Math.ceil((rec.lockedUntil - now) / 1000)),
      };
    }
    if (now - rec.windowStartedAt > PAIR_WINDOW_MS) {
      this.pairingAttempts.delete(clientKey);
    }
    return { allowed: true, retryAfterSec: 0 };
  }

  public recordPairingFailure(clientKey: string): void {
    const now = Date.now();
    this.pruneRateLimitEntries(now);
    const prev = this.pairingAttempts.get(clientKey);
    const rec: PairingAttemptRecord =
      prev && now - prev.windowStartedAt <= PAIR_WINDOW_MS
        ? { ...prev, failures: prev.failures + 1, lastSeenAt: now }
        : { failures: 1, windowStartedAt: now, lockedUntil: 0, lastSeenAt: now };

    if (rec.failures >= PAIR_MAX_ATTEMPTS * 2) {
      rec.lockedUntil = now + PAIR_LOCK_LONG_MS;
    } else if (rec.failures >= PAIR_MAX_ATTEMPTS) {
      rec.lockedUntil = now + PAIR_LOCK_SHORT_MS;
    }
    // Re-insert to maintain LRU insertion order
    this.pairingAttempts.delete(clientKey);
    this.pairingAttempts.set(clientKey, rec);
    this.pruneRateLimitEntries(now);

    this.consecutiveGlobalFailures += 1;
    if (this.consecutiveGlobalFailures >= 10) {
      this.generatePairingCode();
    }
  }

  public resetPairingFailures(clientKey: string): void {
    this.pairingAttempts.delete(clientKey);
    this.consecutiveGlobalFailures = 0;
  }

  public getRateLimitEntryCount(): number {
    return this.pairingAttempts.size;
  }

  /**
   * Validates a 6-digit ASCII numeric pairing code in constant time.
   */
  public verifyPairingCode(code: string): boolean {
    if (typeof code !== 'string') return false;
    const clean = code.replace(/[\s-]+/g, '');
    if (Date.now() > this.pairing.expiresAt) return false;
    if (!SIX_ASCII_DIGITS_RE.test(clean)) return false;
    return timingSafeStringEqual(clean, this.pairing.code);
  }

  /**
   * Verifies a one-time pairing code and immediately rotates it on success.
   */
  public consumePairingCode(code: string): boolean {
    const ok = this.verifyPairingCode(code);
    if (ok) {
      this.generatePairingCode();
    }
    return ok;
  }

  public authenticateToken(candidate: string | undefined): AuthenticatedPrincipal | null {
    if (!candidate || typeof candidate !== 'string') return null;
    const trimmed = candidate.trim();
    if (!trimmed) return null;

    const candidateHash = sha256Hex(trimmed);
    for (const dev of this.devices) {
      if (dev.revoked) continue;
      if (timingSafeStringEqual(candidateHash, dev.tokenHash)) {
        const nowIso = new Date().toISOString();
        if (!dev.lastUsedAt || Date.now() - Date.parse(dev.lastUsedAt) > 60_000) {
          dev.lastUsedAt = nowIso;
          try {
            this.persist();
          } catch {
            // ignore non-fatal lastUsedAt write failure
          }
        }
        return {
          deviceId: dev.id,
          deviceName: dev.name,
          scopes: [...dev.scopes],
          isLegacy: false,
        };
      }
    }

    if (this.legacyToken && timingSafeStringEqual(trimmed, this.legacyToken)) {
      return {
        deviceId: 'legacy-shared',
        deviceName: 'Legacy Shared Token',
        scopes: [...DEFAULT_DEVICE_SCOPES],
        isLegacy: true,
      };
    }

    return null;
  }

  public verifyToken(candidate: string | undefined): boolean {
    return this.authenticateToken(candidate) !== null;
  }

  public hasScope(principal: AuthenticatedPrincipal | undefined, scope: PermissionScope): boolean {
    return Boolean(principal && principal.scopes.includes(scope));
  }

  public middleware = (req: Request, res: Response, next: NextFunction): void => {
    const authHeader = req.headers.authorization;
    const bearer = authHeader?.startsWith('Bearer ') ? authHeader.slice(7).trim() : undefined;
    const principal = this.authenticateToken(bearer);
    if (principal) {
      (req as AuthenticatedRequest).principal = principal;
      next();
      return;
    }
    res.status(401).json({
      error: 'Unauthorized',
      message: 'Valid Authorization: Bearer token required. Pair via QR code or 6-digit pairing code.',
    });
  };

  public requireScope(scope: PermissionScope) {
    return (req: Request, res: Response, next: NextFunction): void => {
      const principal = (req as AuthenticatedRequest).principal;
      if (!this.hasScope(principal, scope)) {
        res.status(403).json({
          error: 'Forbidden',
          message: `Current device credential lacks required scope: ${scope}`,
        });
        return;
      }
      next();
    };
  }
}
