import { execFile, spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
import crypto from 'node:crypto';
import { EventEmitter } from 'node:events';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { Transform } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { Readable } from 'node:stream';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);

export type CloudflaredMode = 'quick' | 'token' | 'external';
export type CloudflaredProtocol = 'auto' | 'http2' | 'quic';
export type CloudflaredState =
  | 'disabled'
  | 'starting'
  | 'connecting'
  | 'connected'
  | 'external'
  | 'error'
  | 'unavailable';

export interface CloudflaredConfig {
  enabled: boolean;
  mode: CloudflaredMode;
  tunnelToken?: string;
  customUrl?: string;
  protocol: CloudflaredProtocol;
  binaryPath?: string;
}

export interface CloudflaredInfo {
  installed: boolean;
  binaryPath: string | null;
  version: string | null;
  enabled: boolean;
  running: boolean;
  mode: CloudflaredMode;
  protocol: CloudflaredProtocol;
  state: CloudflaredState;
  publicUrl: string | null;
  customUrl: string | null;
  hasToken: boolean;
  edgeConnected: boolean;
  connections: number;
  startedAt: string | null;
  lastError: string | null;
  recentLogs: string[];
}

export interface CloudflaredConfigPatch {
  enabled?: boolean;
  mode?: CloudflaredMode;
  tunnelToken?: string;
  customUrl?: string;
  protocol?: CloudflaredProtocol;
  binaryPath?: string;
}

const STATE_DIR = path.join(os.homedir(), '.antigravity-remote');
const CONFIG_FILE = path.join(STATE_DIR, 'cloudflared.json');
const LOCAL_BIN_DIR = path.join(STATE_DIR, 'bin');

const QUICK_TUNNEL_URL_REGEX = /https:\/\/[a-z0-9-]+\.trycloudflare\.com/i;
const MAX_LOG_LINES = 40;
const RESTART_DELAYS_MS = [3000, 6000, 12000, 25000];

export function normalizePublicUrl(raw: string | undefined | null): string | undefined {
  if (!raw) return undefined;
  let cleaned = raw.trim().replace(/^["']|["']$/g, '').replace(/\/+$/, '');
  if (!cleaned) return undefined;
  if (!/^https?:\/\//i.test(cleaned)) {
    cleaned = `https://${cleaned}`;
  }
  try {
    const parsed = new URL(cleaned);
    if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') return undefined;
    return parsed.origin;
  } catch {
    return undefined;
  }
}

function getManagedBinaryPath(): string {
  const filename = process.platform === 'win32' ? 'cloudflared.exe' : 'cloudflared';
  return path.join(LOCAL_BIN_DIR, filename);
}

function getCandidateBinaryPaths(configuredPath?: string): string[] {
  const candidates: string[] = [];
  const envBin = process.env.AGY_CLOUDFLARED_BIN?.trim();
  if (envBin) candidates.push(envBin);
  if (configuredPath?.trim()) candidates.push(configuredPath.trim());
  candidates.push(getManagedBinaryPath());

  if (process.platform === 'win32') {
    const localAppData = process.env.LOCALAPPDATA || '';
    const userProfile = process.env.USERPROFILE || os.homedir();
    const programFiles = process.env.ProgramFiles || 'C:\\Program Files';
    const programFilesX86 = process.env['ProgramFiles(x86)'] || 'C:\\Program Files (x86)';
    candidates.push(
      path.join(programFiles, 'cloudflared', 'cloudflared.exe'),
      path.join(programFilesX86, 'cloudflared', 'cloudflared.exe'),
      path.join(localAppData, 'Microsoft', 'WinGet', 'Links', 'cloudflared.exe'),
      path.join(userProfile, 'scoop', 'shims', 'cloudflared.exe'),
      'C:\\ProgramData\\chocolatey\\bin\\cloudflared.exe'
    );
  } else {
    candidates.push(
      '/opt/homebrew/bin/cloudflared',
      '/usr/local/bin/cloudflared',
      '/usr/bin/cloudflared'
    );
  }

  return Array.from(new Set(candidates.filter(Boolean)));
}

async function probeCloudflaredBinary(bin: string): Promise<string | null> {
  try {
    const { stdout, stderr } = await execFileAsync(bin, ['--version'], {
      timeout: 4000,
      windowsHide: true,
    });
    const combined = `${stdout}\n${stderr}`.trim();
    const match = combined.match(/cloudflared\s+version\s+([^\r\n]+)/i);
    return match ? match[1].trim() : combined.split(/\r?\n/)[0]?.trim() || 'installed';
  } catch {
    return null;
  }
}

export async function detectCloudflaredBinary(configuredPath?: string): Promise<{
  installed: boolean;
  binaryPath: string | null;
  version: string | null;
}> {
  for (const candidate of getCandidateBinaryPaths(configuredPath)) {
    if (!fs.existsSync(candidate)) continue;
    const version = await probeCloudflaredBinary(candidate);
    if (version !== null) {
      return { installed: true, binaryPath: candidate, version };
    }
  }

  // Try PATH lookup directly
  const pathBin = process.platform === 'win32' ? 'cloudflared.exe' : 'cloudflared';
  const pathVersion = await probeCloudflaredBinary(pathBin);
  if (pathVersion !== null) {
    let resolvedPath = pathBin;
    try {
      const locator = process.platform === 'win32' ? 'where.exe' : 'which';
      const { stdout } = await execFileAsync(locator, ['cloudflared'], {
        timeout: 3000,
        windowsHide: true,
      });
      const firstLine = stdout.split(/\r?\n/).map((l) => l.trim()).find(Boolean);
      if (firstLine) resolvedPath = firstLine;
    } catch {
      // keep bare command name
    }
    return { installed: true, binaryPath: resolvedPath, version: pathVersion };
  }

  return { installed: false, binaryPath: null, version: null };
}

const DEFAULT_CLOUDFLARED_VERSION = process.env.AGY_CLOUDFLARED_VERSION?.trim() || '2025.4.0';
const MAX_CLOUDFLARED_DOWNLOAD_BYTES = 120 * 1024 * 1024;
const CLOUDFLARED_DOWNLOAD_TIMEOUT_MS = 60_000;
let installInFlight: Promise<{ binaryPath: string; version: string }> | null = null;

function getReleaseBaseUrl(): string {
  const ver = process.env.AGY_CLOUDFLARED_VERSION?.trim() || DEFAULT_CLOUDFLARED_VERSION;
  if (ver.toLowerCase() === 'latest') {
    return 'https://github.com/cloudflare/cloudflared/releases/latest/download';
  }
  return `https://github.com/cloudflare/cloudflared/releases/download/${encodeURIComponent(ver)}`;
}

function getOfficialDownloadSpec(): { url: string; archiveType: 'raw' | 'tgz' } {
  const platform = process.platform;
  const arch = process.arch;
  const baseUrl = getReleaseBaseUrl();

  if (platform === 'win32') {
    if (arch === 'arm64') {
      return {
        url: `${baseUrl}/cloudflared-windows-arm64.exe`,
        archiveType: 'raw',
      };
    }
    if (arch === 'ia32') {
      return {
        url: `${baseUrl}/cloudflared-windows-386.exe`,
        archiveType: 'raw',
      };
    }
    return {
      url: `${baseUrl}/cloudflared-windows-amd64.exe`,
      archiveType: 'raw',
    };
  }

  if (platform === 'darwin') {
    const darwinArch = arch === 'arm64' ? 'arm64' : 'amd64';
    return {
      url: `${baseUrl}/cloudflared-darwin-${darwinArch}.tgz`,
      archiveType: 'tgz',
    };
  }

  if (platform === 'linux') {
    const linuxArch =
      arch === 'arm64' ? 'arm64' : arch === 'arm' ? 'arm' : arch === 'ia32' ? '386' : 'amd64';
    return {
      url: `${baseUrl}/cloudflared-linux-${linuxArch}`,
      archiveType: 'raw',
    };
  }

  throw new Error(`Unsupported platform for automatic cloudflared download: ${platform}/${arch}`);
}

async function downloadFileWithLimits(url: string, destFile: string): Promise<{ sha256: string; bytes: number }> {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), CLOUDFLARED_DOWNLOAD_TIMEOUT_MS);
  try {
    const response = await fetch(url, {
      redirect: 'follow',
      headers: { 'User-Agent': 'antigravity-pc-bridge' },
      signal: controller.signal,
    });
    if (!response.ok || !response.body) {
      throw new Error(`Failed to download cloudflared (HTTP ${response.status})`);
    }
    const contentLength = Number(response.headers.get('content-length') || 0);
    if (Number.isFinite(contentLength) && contentLength > MAX_CLOUDFLARED_DOWNLOAD_BYTES) {
      throw new Error(`Cloudflared download exceeds size limit (${contentLength} bytes)`);
    }

    const hash = crypto.createHash('sha256');
    let totalBytes = 0;
    const limiter = new Transform({
      transform(chunk: Buffer, _encoding, callback) {
        totalBytes += chunk.length;
        if (totalBytes > MAX_CLOUDFLARED_DOWNLOAD_BYTES) {
          callback(new Error('Cloudflared download exceeded maximum allowed size'));
          return;
        }
        hash.update(chunk);
        callback(null, chunk);
      },
    });

    const writeStream = fs.createWriteStream(destFile, { flags: 'wx' });
    await pipeline(
      Readable.fromWeb(response.body as unknown as import('node:stream/web').ReadableStream),
      limiter,
      writeStream
    );

    const expectedSha = process.env.AGY_CLOUDFLARED_SHA256?.trim().toLowerCase();
    const actualSha = hash.digest('hex');
    if (expectedSha && expectedSha !== actualSha) {
      throw new Error(`Cloudflared SHA-256 mismatch (expected ${expectedSha}, got ${actualSha})`);
    }

    return { sha256: actualSha, bytes: totalBytes };
  } finally {
    clearTimeout(timeout);
  }
}

export async function installCloudflaredBinary(): Promise<{
  binaryPath: string;
  version: string;
}> {
  if (installInFlight) {
    return installInFlight;
  }

  const run = (async () => {
    const spec = getOfficialDownloadSpec();
    const destPath = getManagedBinaryPath();
    fs.mkdirSync(LOCAL_BIN_DIR, { recursive: true });

    const stagingDir = fs.mkdtempSync(path.join(LOCAL_BIN_DIR, '.install-'));
    try {
      const stagedBinary = path.join(stagingDir, path.basename(destPath));
      if (spec.archiveType === 'raw') {
        await downloadFileWithLimits(spec.url, stagedBinary);
        if (process.platform !== 'win32') {
          fs.chmodSync(stagedBinary, 0o755);
        }
      } else {
        const tgzPath = path.join(stagingDir, 'cloudflared.tgz');
        await downloadFileWithLimits(spec.url, tgzPath);
        await execFileAsync('tar', ['-xzf', tgzPath, '-C', stagingDir], {
          timeout: 30000,
          windowsHide: true,
        });
        if (!fs.existsSync(stagedBinary)) {
          throw new Error('Extracted archive did not contain cloudflared binary');
        }
        fs.chmodSync(stagedBinary, 0o755);
      }

      // Verify staged binary BEFORE replacing any existing working installation
      const version = await probeCloudflaredBinary(stagedBinary);
      if (!version) {
        throw new Error('Downloaded cloudflared binary failed verification (--version)');
      }

      const backupPath = `${destPath}.prev`;
      const hadExisting = fs.existsSync(destPath);
      if (hadExisting) {
        try {
          if (fs.existsSync(backupPath)) fs.unlinkSync(backupPath);
          fs.renameSync(destPath, backupPath);
        } catch {
          // On Windows, destination may be locked or replaceable directly
        }
      }

      try {
        fs.renameSync(stagedBinary, destPath);
        if (fs.existsSync(backupPath)) {
          try {
            fs.unlinkSync(backupPath);
          } catch {
            // ignore backup cleanup failure
          }
        }
      } catch (err) {
        if (hadExisting && fs.existsSync(backupPath) && !fs.existsSync(destPath)) {
          try {
            fs.renameSync(backupPath, destPath);
          } catch {
            // ignore rollback failure
          }
        }
        throw err;
      }

      return { binaryPath: destPath, version };
    } finally {
      try {
        fs.rmSync(stagingDir, { recursive: true, force: true });
      } catch {
        // ignore cleanup error
      }
    }
  })().finally(() => {
    installInFlight = null;
  });

  installInFlight = run;
  return run;
}

function defaultConfig(): CloudflaredConfig {
  return {
    enabled: false,
    mode: 'quick',
    protocol: 'auto',
  };
}

function readSavedConfig(): CloudflaredConfig {
  try {
    if (!fs.existsSync(CONFIG_FILE)) return defaultConfig();
    const parsed = JSON.parse(fs.readFileSync(CONFIG_FILE, 'utf8')) as Partial<CloudflaredConfig>;
    return {
      enabled: Boolean(parsed.enabled),
      mode: parsed.mode === 'token' || parsed.mode === 'external' ? parsed.mode : 'quick',
      tunnelToken: typeof parsed.tunnelToken === 'string' && parsed.tunnelToken.trim() ? parsed.tunnelToken.trim() : undefined,
      customUrl: normalizePublicUrl(parsed.customUrl),
      protocol: parsed.protocol === 'http2' || parsed.protocol === 'quic' ? parsed.protocol : 'auto',
      binaryPath: typeof parsed.binaryPath === 'string' && parsed.binaryPath.trim() ? parsed.binaryPath.trim() : undefined,
    };
  } catch {
    return defaultConfig();
  }
}

function saveConfig(config: CloudflaredConfig): void {
  fs.mkdirSync(STATE_DIR, { recursive: true });
  const payload: CloudflaredConfig = {
    enabled: Boolean(config.enabled),
    mode: config.mode,
    protocol: config.protocol,
    ...(config.tunnelToken ? { tunnelToken: config.tunnelToken } : {}),
    ...(config.customUrl ? { customUrl: config.customUrl } : {}),
    ...(config.binaryPath ? { binaryPath: config.binaryPath } : {}),
  };
  fs.writeFileSync(CONFIG_FILE, JSON.stringify(payload, null, 2) + '\n', {
    encoding: 'utf8',
    mode: 0o600,
  });
}

function parseBoolEnv(val: string | undefined): boolean | undefined {
  if (val === undefined) return undefined;
  const lower = val.trim().toLowerCase();
  if (lower === '1' || lower === 'true' || lower === 'yes' || lower === 'on') return true;
  if (lower === '0' || lower === 'false' || lower === 'no' || lower === 'off') return false;
  return undefined;
}

export class CloudflaredManager extends EventEmitter {
  private readonly port: number;
  private config: CloudflaredConfig;
  private proc: ChildProcessWithoutNullStreams | null = null;
  private binaryPath: string | null = null;
  private version: string | null = null;
  private installed = false;

  private state: CloudflaredState = 'disabled';
  private publicUrl: string | null = null;
  private edgeConnected = false;
  private connections = 0;
  private startedAt: string | null = null;
  private lastError: string | null = null;
  private recentLogs: string[] = [];

  private desiredRunning = false;
  private restartAttempt = 0;
  private restartTimer: NodeJS.Timeout | null = null;
  private stopRequested = false;
  private fatalConfigError = false;
  private activeProtocolOverride: CloudflaredProtocol | null = null;

  constructor(port: number, cliOverrides: CloudflaredConfigPatch = {}) {
    super();
    this.port = port;
    this.config = this.buildInitialConfig(cliOverrides);
    if (this.config.mode === 'external' && this.config.enabled && this.config.customUrl) {
      this.state = 'external';
      this.publicUrl = this.config.customUrl;
    }
  }

  private buildInitialConfig(cliOverrides: CloudflaredConfigPatch): CloudflaredConfig {
    const saved = readSavedConfig();
    const envEnabled = parseBoolEnv(process.env.AGY_CLOUDFLARED_ENABLED ?? process.env.AGY_CLOUDFLARED);
    const envMode = process.env.AGY_CLOUDFLARED_MODE?.trim().toLowerCase();
    const envToken = process.env.AGY_CLOUDFLARED_TOKEN?.trim();
    const envUrl = normalizePublicUrl(process.env.AGY_CLOUDFLARED_URL);
    const envProto = process.env.AGY_CLOUDFLARED_PROTOCOL?.trim().toLowerCase();
    const envBin = process.env.AGY_CLOUDFLARED_BIN?.trim();

    const merged: CloudflaredConfig = { ...saved };

    if (envBin) merged.binaryPath = envBin;
    if (envToken) {
      merged.tunnelToken = envToken;
      if (!envMode) merged.mode = 'token';
    }
    if (envUrl) merged.customUrl = envUrl;
    if (envMode === 'quick' || envMode === 'token' || envMode === 'external') {
      merged.mode = envMode;
    }
    if (envProto === 'auto' || envProto === 'http2' || envProto === 'quic') {
      merged.protocol = envProto;
    }
    if (envEnabled !== undefined) {
      merged.enabled = envEnabled;
    } else if (envToken || (envMode === 'external' && envUrl)) {
      merged.enabled = true;
    }

    if (cliOverrides.binaryPath) merged.binaryPath = cliOverrides.binaryPath;
    if (cliOverrides.tunnelToken) {
      merged.tunnelToken = cliOverrides.tunnelToken.trim();
      if (!cliOverrides.mode) merged.mode = 'token';
    }
    if (cliOverrides.customUrl) {
      merged.customUrl = normalizePublicUrl(cliOverrides.customUrl);
    }
    if (cliOverrides.mode) merged.mode = cliOverrides.mode;
    if (cliOverrides.protocol) merged.protocol = cliOverrides.protocol;
    if (cliOverrides.enabled !== undefined) merged.enabled = cliOverrides.enabled;

    return merged;
  }

  public async refreshBinary(): Promise<{
    installed: boolean;
    binaryPath: string | null;
    version: string | null;
  }> {
    const detected = await detectCloudflaredBinary(this.config.binaryPath);
    this.installed = detected.installed;
    this.binaryPath = detected.binaryPath;
    this.version = detected.version;
    return detected;
  }

  public getInfo(): CloudflaredInfo {
    const effectiveUrl =
      this.config.mode === 'quick'
        ? this.publicUrl
        : this.config.mode === 'external'
          ? this.config.enabled
            ? this.config.customUrl ?? null
            : null
          : this.publicUrl || this.config.customUrl || null;

    return {
      installed: this.installed,
      binaryPath: this.binaryPath,
      version: this.version,
      enabled: this.config.enabled,
      running: Boolean(this.proc) || (this.config.mode === 'external' && this.config.enabled && Boolean(this.config.customUrl)),
      mode: this.config.mode,
      protocol: this.activeProtocolOverride ?? this.config.protocol,
      state: this.state,
      publicUrl: this.config.enabled || this.proc ? effectiveUrl : null,
      customUrl: this.config.customUrl ?? null,
      hasToken: Boolean(this.config.tunnelToken),
      edgeConnected: this.edgeConnected,
      connections: this.connections,
      startedAt: this.startedAt,
      lastError: this.lastError,
      recentLogs: [...this.recentLogs],
    };
  }

  public async startIfEnabled(waitForUrlMs = 10000): Promise<CloudflaredInfo> {
    await this.refreshBinary();
    if (!this.config.enabled) {
      this.state = this.installed ? 'disabled' : 'unavailable';
      return this.getInfo();
    }
    return this.start(undefined, waitForUrlMs);
  }

  public async start(patch?: CloudflaredConfigPatch, waitForReadyMs = 8000): Promise<CloudflaredInfo> {
    if (patch) {
      this.applyConfigPatch(patch, false);
    }
    this.config.enabled = true;
    saveConfig(this.config);

    if (this.restartTimer) {
      clearTimeout(this.restartTimer);
      this.restartTimer = null;
    }

    if (this.config.mode === 'external') {
      await this.stopChildProcess();
      await this.refreshBinary();
      if (!this.config.customUrl) {
        this.state = 'error';
        this.lastError = 'External tunnel mode requires a valid customUrl (e.g. https://agy.example.com)';
      } else {
        this.state = 'external';
        this.publicUrl = this.config.customUrl;
        this.edgeConnected = true;
        this.lastError = null;
      }
      this.emit('status', this.getInfo());
      return this.getInfo();
    }

    const detected = await this.refreshBinary();
    if (!detected.installed || !detected.binaryPath) {
      this.desiredRunning = false;
      this.state = 'unavailable';
      this.lastError = 'cloudflared executable not found. Install cloudflared or use the install helper.';
      this.emit('status', this.getInfo());
      return this.getInfo();
    }

    if (this.config.mode === 'token' && !this.config.tunnelToken) {
      this.desiredRunning = false;
      this.state = 'error';
      this.lastError = 'Named tunnel mode requires a Cloudflare Tunnel Token.';
      this.emit('status', this.getInfo());
      return this.getInfo();
    }

    await this.stopChildProcess();
    this.desiredRunning = true;
    this.stopRequested = false;
    this.fatalConfigError = false;
    this.restartAttempt = 0;
    this.activeProtocolOverride = null;

    this.spawnTunnelProcess();

    if (waitForReadyMs > 0) {
      await this.waitUntilReady(waitForReadyMs);
    }
    return this.getInfo();
  }

  public async stop(persistDisabled = true): Promise<CloudflaredInfo> {
    this.desiredRunning = false;
    this.stopRequested = true;
    if (this.restartTimer) {
      clearTimeout(this.restartTimer);
      this.restartTimer = null;
    }
    if (persistDisabled) {
      this.config.enabled = false;
      saveConfig(this.config);
    }
    await this.stopChildProcess();
    this.publicUrl = null;
    this.edgeConnected = false;
    this.connections = 0;
    this.startedAt = null;
    this.lastError = null;
    this.state = this.installed ? 'disabled' : 'unavailable';
    this.emit('status', this.getInfo());
    return this.getInfo();
  }

  public async updateConfig(patch: CloudflaredConfigPatch, restartIfActive = true): Promise<CloudflaredInfo> {
    const wasEnabled = this.config.enabled || Boolean(this.proc);
    this.applyConfigPatch(patch, true);

    if (patch.enabled === false) {
      return this.stop(true);
    }
    if (patch.enabled === true || (restartIfActive && wasEnabled)) {
      return this.start(undefined, 6000);
    }

    await this.refreshBinary();
    if (!this.config.enabled) {
      this.state = this.installed ? 'disabled' : 'unavailable';
    }
    this.emit('status', this.getInfo());
    return this.getInfo();
  }

  public async installBinary(): Promise<CloudflaredInfo> {
    const res = await installCloudflaredBinary();
    this.installed = true;
    this.binaryPath = res.binaryPath;
    this.version = res.version;
    this.lastError = null;
    if (!this.proc && !this.config.enabled) {
      this.state = 'disabled';
    }
    this.appendLog(`Installed cloudflared ${res.version} to ${res.binaryPath}`);
    this.emit('status', this.getInfo());
    return this.getInfo();
  }

  private applyConfigPatch(patch: CloudflaredConfigPatch, persist: boolean): void {
    if (patch.mode === 'quick' || patch.mode === 'token' || patch.mode === 'external') {
      this.config.mode = patch.mode;
    }
    if (typeof patch.tunnelToken === 'string') {
      const cleanToken = patch.tunnelToken.trim();
      this.config.tunnelToken = cleanToken || undefined;
    }
    if (typeof patch.customUrl === 'string') {
      this.config.customUrl = normalizePublicUrl(patch.customUrl);
    }
    if (patch.protocol === 'auto' || patch.protocol === 'http2' || patch.protocol === 'quic') {
      this.config.protocol = patch.protocol;
    }
    if (typeof patch.binaryPath === 'string') {
      this.config.binaryPath = patch.binaryPath.trim() || undefined;
    }
    if (typeof patch.enabled === 'boolean') {
      this.config.enabled = patch.enabled;
    }
    if (persist) {
      saveConfig(this.config);
    }
  }

  private async waitUntilReady(timeoutMs: number): Promise<void> {
    if (this.isReadyForTraffic()) return;
    await new Promise<void>((resolve) => {
      let settled = false;
      let graceTimer: NodeJS.Timeout | null = null;
      const done = () => {
        if (settled) return;
        settled = true;
        clearTimeout(overallTimer);
        if (graceTimer) clearTimeout(graceTimer);
        this.off('status', check);
        resolve();
      };
      const check = () => {
        if (this.state === 'error' || this.state === 'unavailable' || this.state === 'disabled') {
          done();
          return;
        }
        if (this.config.mode === 'quick') {
          if (this.publicUrl && this.edgeConnected) {
            done();
            return;
          }
          if (this.publicUrl && !graceTimer) {
            graceTimer = setTimeout(done, 2500);
          }
        } else if (this.edgeConnected) {
          done();
        }
      };
      const overallTimer = setTimeout(done, timeoutMs);
      this.on('status', check);
      check();
    });
  }

  private isReadyForTraffic(): boolean {
    if (this.config.mode === 'quick') {
      return Boolean(this.publicUrl) && this.edgeConnected;
    }
    return this.edgeConnected;
  }

  private spawnTunnelProcess(): void {
    if (!this.binaryPath) return;

    const effectiveProtocol = this.activeProtocolOverride ?? this.config.protocol;
    const args: string[] = ['tunnel', '--no-autoupdate'];
    if (effectiveProtocol !== 'auto') {
      args.push('--protocol', effectiveProtocol);
    }

    if (this.config.mode === 'token' && this.config.tunnelToken) {
      args.push('run', '--token', this.config.tunnelToken);
      this.publicUrl = this.config.customUrl ?? null;
    } else {
      args.push('--url', `http://127.0.0.1:${this.port}`);
      this.publicUrl = null;
    }

    this.state = 'starting';
    this.edgeConnected = false;
    this.connections = 0;
    this.startedAt = new Date().toISOString();
    this.lastError = null;
    this.appendLog(`Starting cloudflared (${this.config.mode}, protocol=${effectiveProtocol}) -> http://127.0.0.1:${this.port}`);

    const proc = spawn(this.binaryPath, args, {
      stdio: ['pipe', 'pipe', 'pipe'],
      windowsHide: true,
    });
    this.proc = proc;
    this.emit('status', this.getInfo());

    let stdoutBuf = '';
    let stderrBuf = '';

    const handleChunk = (chunk: Buffer, isStderr: boolean) => {
      const text = chunk.toString('utf8');
      if (isStderr) {
        stderrBuf += text;
        const lines = stderrBuf.split(/\r?\n/);
        stderrBuf = lines.pop() ?? '';
        for (const line of lines) this.handleLogLine(line, proc);
      } else {
        stdoutBuf += text;
        const lines = stdoutBuf.split(/\r?\n/);
        stdoutBuf = lines.pop() ?? '';
        for (const line of lines) this.handleLogLine(line, proc);
      }
    };

    proc.stdout.on('data', (chunk: Buffer) => handleChunk(chunk, false));
    proc.stderr.on('data', (chunk: Buffer) => handleChunk(chunk, true));

    proc.on('error', (err) => {
      if (this.proc !== proc) return;
      this.proc = null;
      this.state = 'error';
      this.lastError = err.message;
      this.appendLog(`Process error: ${err.message}`);
      this.emit('status', this.getInfo());
      this.scheduleRestart();
    });

    proc.on('close', (code, signal) => {
      if (stdoutBuf.trim()) this.handleLogLine(stdoutBuf.trim(), proc);
      if (stderrBuf.trim()) this.handleLogLine(stderrBuf.trim(), proc);
      if (this.proc !== proc) return;
      this.proc = null;
      this.edgeConnected = false;
      this.connections = 0;

      if (this.stopRequested || !this.desiredRunning) {
        this.state = 'disabled';
        this.emit('status', this.getInfo());
        return;
      }

      if (this.fatalConfigError) {
        this.state = 'error';
        this.emit('status', this.getInfo());
        return;
      }

      this.state = 'error';
      if (!this.lastError) {
        this.lastError = `cloudflared exited unexpectedly (code=${code ?? 'null'}, signal=${signal ?? 'none'})`;
      }
      this.appendLog(`Tunnel process closed (code=${code ?? 'null'}, signal=${signal ?? 'none'})`);
      this.emit('status', this.getInfo());
      this.scheduleRestart();
    });
  }

  private handleLogLine(rawLine: string, owner: ChildProcessWithoutNullStreams): void {
    if (this.proc !== owner) return;
    const line = rawLine.trim();
    if (!line) return;

    this.appendLog(line);

    if (this.config.mode === 'quick') {
      const urlMatch = line.match(QUICK_TUNNEL_URL_REGEX);
      if (urlMatch) {
        const discovered = urlMatch[0];
        if (this.publicUrl !== discovered) {
          this.publicUrl = discovered;
          if (!this.edgeConnected) this.state = 'connecting';
          this.emit('url', discovered);
          this.emit('status', this.getInfo());
        }
      }
    }

    if (/Registered tunnel connection/i.test(line)) {
      this.connections += 1;
      this.edgeConnected = true;
      this.restartAttempt = 0;
      this.lastError = null;
      if (this.config.mode === 'token' || this.publicUrl) {
        this.state = 'connected';
      } else {
        this.state = 'connecting';
      }
      this.emit('status', this.getInfo());
      return;
    }

    if (/Unregistered tunnel connection/i.test(line)) {
      this.connections = Math.max(0, this.connections - 1);
      if (this.connections === 0) {
        this.edgeConnected = false;
        if (this.state === 'connected') this.state = 'connecting';
        this.emit('status', this.getInfo());
      }
      return;
    }

    if (/Provided Tunnel token is not valid|Unauthorized|Invalid tunnel token/i.test(line)) {
      this.fatalConfigError = true;
      this.lastError = 'Invalid Cloudflare Tunnel token.';
      this.state = 'error';
      this.emit('status', this.getInfo());
      return;
    }

    if (
      this.config.protocol === 'auto' &&
      this.activeProtocolOverride === null &&
      !this.edgeConnected &&
      /failed to dial to edge with quic|timeout: no recent network activity/i.test(line)
    ) {
      // Fall back to HTTP/2 when UDP/QUIC is blocked on the network
      this.activeProtocolOverride = 'http2';
      this.appendLog('QUIC connection failed; switching cloudflared transport to http2...');
      void this.restartWithHttp2Fallback();
    }
  }

  private async restartWithHttp2Fallback(): Promise<void> {
    if (!this.desiredRunning) return;
    await this.stopChildProcess();
    if (this.desiredRunning) {
      this.spawnTunnelProcess();
    }
  }

  private scheduleRestart(): void {
    if (!this.desiredRunning || this.stopRequested || this.fatalConfigError) return;
    if (this.restartTimer) return;
    const delay = RESTART_DELAYS_MS[Math.min(this.restartAttempt, RESTART_DELAYS_MS.length - 1)];
    this.restartAttempt += 1;
    this.appendLog(`Scheduling cloudflared restart in ${Math.round(delay / 1000)}s...`);
    this.restartTimer = setTimeout(() => {
      this.restartTimer = null;
      if (this.desiredRunning && !this.stopRequested && !this.proc) {
        this.spawnTunnelProcess();
      }
    }, delay);
  }

  private async stopChildProcess(): Promise<void> {
    const proc = this.proc;
    this.proc = null;
    if (!proc) return;

    await new Promise<void>((resolve) => {
      let finished = false;
      const done = () => {
        if (finished) return;
        finished = true;
        clearTimeout(forceTimer);
        resolve();
      };
      proc.once('close', done);
      try {
        proc.kill('SIGTERM');
      } catch {
        done();
      }
      const forceTimer = setTimeout(() => {
        try {
          proc.kill('SIGKILL');
        } catch {
          // already closed
        }
        done();
      }, 1500);
    });
  }

  private appendLog(raw: string): void {
    let sanitized = raw;
    if (this.config.tunnelToken && this.config.tunnelToken.length >= 8) {
      sanitized = sanitized.split(this.config.tunnelToken).join('[REDACTED_TOKEN]');
    }
    this.recentLogs.push(sanitized);
    if (this.recentLogs.length > MAX_LOG_LINES) {
      this.recentLogs.splice(0, this.recentLogs.length - MAX_LOG_LINES);
    }
  }
}
