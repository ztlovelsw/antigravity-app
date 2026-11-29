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

export type ExecFileFn = (
  file: string,
  args: readonly string[],
  options?: { timeout?: number; windowsHide?: boolean }
) => Promise<{ stdout: string; stderr: string }>;

export type SpawnFn = typeof spawn;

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

export type CloudflaredBinarySource = 'local' | 'managed';

export interface CloudflaredConfig {
  enabled: boolean;
  mode: CloudflaredMode;
  tunnelToken?: string;
  customUrl?: string;
  protocol: CloudflaredProtocol;
  binaryPath?: string;
  binaryPathSource?: CloudflaredBinarySource;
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

export async function probeCloudflaredBinary(
  bin: string,
  execFileFn: ExecFileFn = execFileAsync
): Promise<string | null> {
  try {
    const { stdout, stderr } = await execFileFn(bin, ['--version'], {
      timeout: 4000,
      windowsHide: true,
    });
    const combined = `${stdout}\n${stderr}`.trim();
    const match = combined.match(/\bcloudflared\s+version\s+([^\r\n]+)/i);
    return match ? match[1].trim() : null;
  } catch {
    return null;
  }
}

export async function detectCloudflaredBinary(
  configuredPath?: string,
  execFileFn: ExecFileFn = execFileAsync
): Promise<{
  installed: boolean;
  binaryPath: string | null;
  version: string | null;
}> {
  for (const candidate of getCandidateBinaryPaths(configuredPath)) {
    if (!fs.existsSync(candidate)) continue;
    const version = await probeCloudflaredBinary(candidate, execFileFn);
    if (version !== null) {
      return { installed: true, binaryPath: candidate, version };
    }
  }

  // Try PATH lookup directly
  const pathBin = process.platform === 'win32' ? 'cloudflared.exe' : 'cloudflared';
  const pathVersion = await probeCloudflaredBinary(pathBin, execFileFn);
  if (pathVersion !== null) {
    let resolvedPath = pathBin;
    try {
      const locator = process.platform === 'win32' ? 'where.exe' : 'which';
      const { stdout } = await execFileFn(locator, ['cloudflared'], {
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

function readSavedConfig(configFile = CONFIG_FILE): CloudflaredConfig {
  try {
    if (!fs.existsSync(configFile)) return defaultConfig();
    const parsed = JSON.parse(fs.readFileSync(configFile, 'utf8')) as Partial<
      CloudflaredConfig & { binaryPathTrustedLocal?: boolean }
    >;
    const rawBinaryPath =
      typeof parsed.binaryPath === 'string' && parsed.binaryPath.trim() ? parsed.binaryPath.trim() : undefined;
    const hasTrustedLocalProvenance =
      parsed.binaryPathSource === 'local' || parsed.binaryPathTrustedLocal === true;
    if (rawBinaryPath && !hasTrustedLocalProvenance) {
      console.warn(
        '[Cloudflared] Ignoring persisted custom binaryPath without trusted local provenance; configure locally via /pair, CLI, or AGY_CLOUDFLARED_BIN.'
      );
    }
    return {
      enabled: Boolean(parsed.enabled),
      mode: parsed.mode === 'token' || parsed.mode === 'external' ? parsed.mode : 'quick',
      tunnelToken: typeof parsed.tunnelToken === 'string' && parsed.tunnelToken.trim() ? parsed.tunnelToken.trim() : undefined,
      customUrl: normalizePublicUrl(parsed.customUrl),
      protocol: parsed.protocol === 'http2' || parsed.protocol === 'quic' ? parsed.protocol : 'auto',
      ...(rawBinaryPath && hasTrustedLocalProvenance
        ? { binaryPath: rawBinaryPath, binaryPathSource: 'local' as const }
        : {}),
    };
  } catch {
    return defaultConfig();
  }
}

function saveConfig(config: CloudflaredConfig, stateDir = STATE_DIR, configFile = CONFIG_FILE): void {
  fs.mkdirSync(stateDir, { recursive: true });
  const hasTrustedBinary = Boolean(config.binaryPath && config.binaryPathSource === 'local');
  const payload: CloudflaredConfig = {
    enabled: Boolean(config.enabled),
    mode: config.mode,
    protocol: config.protocol,
    ...(config.tunnelToken ? { tunnelToken: config.tunnelToken } : {}),
    ...(config.customUrl ? { customUrl: config.customUrl } : {}),
    ...(hasTrustedBinary ? { binaryPath: config.binaryPath, binaryPathSource: 'local' as const } : {}),
  };
  fs.writeFileSync(configFile, JSON.stringify(payload, null, 2) + '\n', {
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

export interface CloudflaredManagerDeps {
  execFileFn?: ExecFileFn;
  spawnFn?: SpawnFn;
  stateDir?: string;
  configFile?: string;
  detectBinaryFn?: (
    configuredPath?: string
  ) => Promise<{ installed: boolean; binaryPath: string | null; version: string | null }>;
}

export class CloudflaredManager extends EventEmitter {
  private readonly port: number;
  private readonly execFileFn: ExecFileFn;
  private readonly spawnFn: SpawnFn;
  private readonly stateDir: string;
  private readonly configFile: string;
  private readonly detectBinaryFn?: CloudflaredManagerDeps['detectBinaryFn'];
  private config: CloudflaredConfig;
  private proc: ChildProcessWithoutNullStreams | null = null;
  private procExitPromises = new Map<ChildProcessWithoutNullStreams, Promise<void>>();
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
  private operationEpoch = 0;
  private transitionChain: Promise<void> = Promise.resolve();

  constructor(port: number, cliOverrides: CloudflaredConfigPatch = {}, deps: CloudflaredManagerDeps = {}) {
    super();
    this.port = port;
    this.execFileFn = deps.execFileFn ?? execFileAsync;
    this.spawnFn = deps.spawnFn ?? spawn;
    this.stateDir = deps.stateDir ?? STATE_DIR;
    this.configFile = deps.configFile ?? path.join(this.stateDir, 'cloudflared.json');
    this.detectBinaryFn = deps.detectBinaryFn;
    this.config = this.buildInitialConfig(cliOverrides);
    if (this.config.mode === 'external' && this.config.enabled && this.config.customUrl) {
      this.state = 'external';
      this.publicUrl = this.config.customUrl;
    }
  }

  private enqueueTransition<T>(fn: () => Promise<T>): Promise<T> {
    const next = this.transitionChain.then(fn, fn);
    this.transitionChain = next.then(
      () => undefined,
      () => undefined
    );
    return next;
  }

  private buildInitialConfig(cliOverrides: CloudflaredConfigPatch): CloudflaredConfig {
    const saved = readSavedConfig(this.configFile);
    const envEnabled = parseBoolEnv(process.env.AGY_CLOUDFLARED_ENABLED ?? process.env.AGY_CLOUDFLARED);
    const envMode = process.env.AGY_CLOUDFLARED_MODE?.trim().toLowerCase();
    const envToken = process.env.AGY_CLOUDFLARED_TOKEN?.trim();
    const envUrl = normalizePublicUrl(process.env.AGY_CLOUDFLARED_URL);
    const envProto = process.env.AGY_CLOUDFLARED_PROTOCOL?.trim().toLowerCase();
    const envBin = process.env.AGY_CLOUDFLARED_BIN?.trim();

    const merged: CloudflaredConfig = { ...saved };

    if (envBin) {
      merged.binaryPath = envBin;
      merged.binaryPathSource = 'local';
    }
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

    if (cliOverrides.binaryPath !== undefined) {
      const cleanCliBin = cliOverrides.binaryPath.trim();
      merged.binaryPath = cleanCliBin || undefined;
      merged.binaryPathSource = cleanCliBin ? 'local' : undefined;
    }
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
    const configuredPath = this.config.binaryPath;
    const detected = this.detectBinaryFn
      ? await this.detectBinaryFn(configuredPath)
      : await detectCloudflaredBinary(configuredPath, this.execFileFn);
    if (this.config.binaryPath === configuredPath) {
      this.installed = detected.installed;
      this.binaryPath = detected.binaryPath;
      this.version = detected.version;
    }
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
    const epoch = ++this.operationEpoch;
    let shouldWait = false;
    await this.enqueueTransition(async () => {
      if (epoch !== this.operationEpoch) return;
      await this.refreshBinary();
      if (epoch !== this.operationEpoch) return;
      if (!this.config.enabled) {
        this.state = this.installed ? 'disabled' : 'unavailable';
        return;
      }
      shouldWait = await this.startLocked(epoch, undefined);
    });
    if (shouldWait && waitForUrlMs > 0 && epoch === this.operationEpoch) {
      await this.waitUntilReady(waitForUrlMs, epoch);
    }
    return this.getInfo();
  }

  public async start(
    patch?: CloudflaredConfigPatch,
    waitForReadyMs = 8000,
    options: { allowBinaryPath?: boolean } = {}
  ): Promise<CloudflaredInfo> {
    if (options.allowBinaryPath === false && patch && patch.binaryPath !== undefined) {
      throw new Error('Modifying cloudflared binaryPath is restricted to local PC management.');
    }
    const epoch = ++this.operationEpoch;
    let shouldWait = false;
    await this.enqueueTransition(async () => {
      shouldWait = await this.startLocked(epoch, patch, options);
    });
    if (shouldWait && waitForReadyMs > 0 && epoch === this.operationEpoch) {
      await this.waitUntilReady(waitForReadyMs, epoch);
    }
    return this.getInfo();
  }

  private async startLocked(
    epoch: number,
    patch?: CloudflaredConfigPatch,
    options: { allowBinaryPath?: boolean } = {}
  ): Promise<boolean> {
    if (epoch !== this.operationEpoch) {
      if (patch) {
        this.applyConfigPatch(patch, true, options);
      }
      return false;
    }
    if (patch) {
      this.applyConfigPatch(patch, false, options);
    }
    this.config.enabled = true;
    saveConfig(this.config, this.stateDir, this.configFile);

    if (this.restartTimer) {
      clearTimeout(this.restartTimer);
      this.restartTimer = null;
    }

    if (this.config.mode === 'external') {
      await this.stopChildProcess();
      if (epoch !== this.operationEpoch) return false;
      await this.refreshBinary();
      if (epoch !== this.operationEpoch) return false;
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
      return false;
    }

    const detected = await this.refreshBinary();
    if (epoch !== this.operationEpoch) {
      return false;
    }
    if (!detected.installed || !detected.binaryPath) {
      await this.stopChildProcess();
      if (epoch !== this.operationEpoch) return false;
      this.desiredRunning = false;
      this.state = 'unavailable';
      this.lastError = 'cloudflared executable not found. Install cloudflared or use the install helper.';
      this.emit('status', this.getInfo());
      return false;
    }
    const resolvedBinaryPath = detected.binaryPath;

    if (this.config.mode === 'token' && !this.config.tunnelToken) {
      await this.stopChildProcess();
      if (epoch !== this.operationEpoch) return false;
      this.desiredRunning = false;
      this.state = 'error';
      this.lastError = 'Named tunnel mode requires a Cloudflare Tunnel Token.';
      this.emit('status', this.getInfo());
      return false;
    }

    await this.stopChildProcess();
    if (epoch !== this.operationEpoch) {
      return false;
    }
    this.installed = detected.installed;
    this.binaryPath = resolvedBinaryPath;
    this.version = detected.version;
    this.desiredRunning = true;
    this.stopRequested = false;
    this.fatalConfigError = false;
    this.restartAttempt = 0;
    this.activeProtocolOverride = null;

    this.spawnTunnelProcess(resolvedBinaryPath);
    return true;
  }

  public async stop(persistDisabled = true): Promise<CloudflaredInfo> {
    const epoch = ++this.operationEpoch;
    return this.enqueueTransition(() => this.stopLocked(epoch, persistDisabled));
  }

  private async stopLocked(_epoch: number, persistDisabled: boolean): Promise<CloudflaredInfo> {
    this.desiredRunning = false;
    this.stopRequested = true;
    if (this.restartTimer) {
      clearTimeout(this.restartTimer);
      this.restartTimer = null;
    }
    if (persistDisabled) {
      this.config.enabled = false;
      saveConfig(this.config, this.stateDir, this.configFile);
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

  public async updateConfig(
    patch: CloudflaredConfigPatch,
    restartIfActive = true,
    options: { allowBinaryPath?: boolean } = {}
  ): Promise<CloudflaredInfo> {
    if (options.allowBinaryPath === false && patch.binaryPath !== undefined) {
      throw new Error('Modifying cloudflared binaryPath is restricted to local PC management.');
    }
    const affectsLifecycle = patch.enabled !== undefined || restartIfActive;
    const epoch = affectsLifecycle ? ++this.operationEpoch : this.operationEpoch;
    let shouldWait = false;
    await this.enqueueTransition(async () => {
      const wasEnabled = this.config.enabled || Boolean(this.proc);
      this.applyConfigPatch(patch, true, options);

      if (patch.enabled === false) {
        await this.stopLocked(epoch, true);
        return;
      }
      if (patch.enabled === true || (restartIfActive && wasEnabled)) {
        if (epoch !== this.operationEpoch) return;
        shouldWait = await this.startLocked(epoch, undefined, options);
        return;
      }

      if (epoch !== this.operationEpoch) return;
      await this.refreshBinary();
      if (epoch !== this.operationEpoch) return;
      if (!this.config.enabled) {
        this.state = this.installed ? 'disabled' : 'unavailable';
      }
      this.emit('status', this.getInfo());
    });
    if (shouldWait && epoch === this.operationEpoch) {
      await this.waitUntilReady(6000, epoch);
    }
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

  private applyConfigPatch(
    patch: CloudflaredConfigPatch,
    persist: boolean,
    options: { allowBinaryPath?: boolean } = {}
  ): void {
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
    if (options.allowBinaryPath !== false && typeof patch.binaryPath === 'string') {
      const cleanBin = patch.binaryPath.trim();
      this.config.binaryPath = cleanBin || undefined;
      this.config.binaryPathSource = cleanBin ? 'local' : undefined;
    }
    if (typeof patch.enabled === 'boolean') {
      this.config.enabled = patch.enabled;
    }
    if (persist) {
      saveConfig(this.config, this.stateDir, this.configFile);
    }
  }

  private async waitUntilReady(timeoutMs: number, expectedEpoch = this.operationEpoch): Promise<void> {
    if (this.isReadyForTraffic() || expectedEpoch !== this.operationEpoch) return;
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
        if (
          expectedEpoch !== this.operationEpoch ||
          this.state === 'error' ||
          this.state === 'unavailable' ||
          this.state === 'disabled'
        ) {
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

  private spawnTunnelProcess(resolvedBinaryPath = this.binaryPath): void {
    if (!resolvedBinaryPath) return;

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

    const proc = this.spawnFn(resolvedBinaryPath, args, {
      stdio: ['pipe', 'pipe', 'pipe'],
      windowsHide: true,
    });
    this.proc = proc;
    const exitPromise = new Promise<void>((resolve) => {
      let finished = false;
      const finish = () => {
        if (finished) return;
        finished = true;
        this.procExitPromises.delete(proc);
        resolve();
      };
      proc.once('close', finish);
      proc.once('exit', finish);
      proc.once('error', () => {
        if (proc.pid === undefined) {
          finish();
        }
      });
    });
    this.procExitPromises.set(proc, exitPromise);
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
      this.state = 'error';
      this.lastError = err.message;
      this.appendLog(`Process error: ${err.message}`);
      if (proc.pid === undefined) {
        this.proc = null;
        this.emit('status', this.getInfo());
        this.scheduleRestart();
      } else {
        // Running child emitted an error (e.g. failed signal delivery); keep tracking until exit/close.
        this.emit('status', this.getInfo());
      }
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
    const epoch = this.operationEpoch;
    await this.enqueueTransition(async () => {
      if (epoch !== this.operationEpoch || !this.desiredRunning || this.stopRequested) return;
      await this.stopChildProcess();
      if (epoch !== this.operationEpoch || !this.desiredRunning || this.stopRequested) return;
      this.spawnTunnelProcess();
    });
  }

  private scheduleRestart(): void {
    if (!this.desiredRunning || this.stopRequested || this.fatalConfigError) return;
    if (this.restartTimer) return;
    const delay = RESTART_DELAYS_MS[Math.min(this.restartAttempt, RESTART_DELAYS_MS.length - 1)];
    const scheduledEpoch = this.operationEpoch;
    this.restartAttempt += 1;
    this.appendLog(`Scheduling cloudflared restart in ${Math.round(delay / 1000)}s...`);
    this.restartTimer = setTimeout(() => {
      this.restartTimer = null;
      void this.enqueueTransition(async () => {
        if (
          scheduledEpoch !== this.operationEpoch ||
          !this.desiredRunning ||
          this.stopRequested ||
          this.fatalConfigError ||
          this.proc
        ) {
          return;
        }
        await this.stopChildProcess();
        if (scheduledEpoch !== this.operationEpoch || !this.desiredRunning || this.stopRequested) {
          return;
        }
        this.spawnTunnelProcess();
      });
    }, delay);
  }

  private async stopChildProcess(): Promise<void> {
    const proc = this.proc;
    this.proc = null;
    const pendingExits = Array.from(this.procExitPromises.values());
    if (!proc && pendingExits.length === 0) return;

    if (proc) {
      const forceTimer = setTimeout(() => {
        try {
          proc.kill('SIGKILL');
        } catch {
          // already closed
        }
      }, 1500);
      try {
        try {
          proc.kill('SIGTERM');
        } catch {
          // ignore
        }
        await Promise.all(pendingExits);
      } finally {
        clearTimeout(forceTimer);
        this.edgeConnected = false;
        this.connections = 0;
      }
    } else {
      try {
        await Promise.all(pendingExits);
      } finally {
        this.edgeConnected = false;
        this.connections = 0;
      }
    }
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
