import http from 'node:http';
import os from 'node:os';
import cors from 'cors';
import express, { type NextFunction, type Request, type Response } from 'express';
import QRCode from 'qrcode';
import { WebSocketServer, WebSocket } from 'ws';
import { AuthManager } from './auth.js';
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
  getConversationTranscript,
  listArtifacts,
  listConversations,
  readArtifact,
} from './conversations.js';
import { getTailscaleInfo, type TailscaleInfo } from './tailscale.js';
import {
  getConversationContext,
  getQuotaSummary,
  getQuotaSummaryLive,
  invalidateQuotaCache,
} from './telemetry.js';
import {
  browseHostDirectories,
  createHostDirectory,
  getGitOverview,
  getTrustedWorkspaces,
  listWorkspaceFiles,
  readWorkspaceFile,
  runQuickCommand,
  saveUploadedAttachment,
  searchWorkspaceFiles,
  trustWorkspaceDirectory,
} from './workspace.js';

interface CliOptions {
  help: boolean;
  installCloudflared: boolean;
  port?: number;
  cloudflared: CloudflaredConfigPatch;
}

function parseCliArgs(argv: string[]): CliOptions {
  const opts: CliOptions = {
    help: false,
    installCloudflared: false,
    cloudflared: {},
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
  -h, --help                           Show this help message
`);
}

const cli = parseCliArgs(process.argv.slice(2));
const PORT = cli.port ?? Number(process.env.AGY_BRIDGE_PORT || 18765);
const auth = new AuthManager();
const runner = new AgyRunner();
runner.on('stream', (ev: StreamEvent) => {
  if (ev.type === 'result' || ev.type === 'error' || ev.type === 'aborted') {
    invalidateQuotaCache(true);
  }
});
const cloudflared = new CloudflaredManager(PORT, cli.cloudflared);
const app = express();

app.use(cors());
app.use(express.json({ limit: '28mb' }));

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
  if (!isDirectLocalRequest(req)) {
    res.status(403).send('Pairing dashboard is strictly restricted to direct localhost access on this PC.');
    return;
  }
  next();
}

function getClientKey(req: Request): string {
  const cfIp = typeof req.headers['cf-connecting-ip'] === 'string' ? req.headers['cf-connecting-ip'].trim() : '';
  if (cfIp && isLoopbackSocket(req.socket.remoteAddress)) {
    return `cf:${cfIp}`;
  }
  return req.socket.remoteAddress || 'unknown';
}

type QrChannelChoice = 'auto' | 'cloudflared' | 'tailscale';

interface QrPairPayload {
  v: number;
  host: string;
  port: number;
  token: string;
  name: string;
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
  const token = auth.getToken();
  const tunnelUrl = cf.publicUrl || undefined;
  const tailscaleIp = ts.selfIp || undefined;

  if (preferred === 'tailscale' || (!tunnelUrl && tailscaleIp)) {
    return {
      v: 2,
      host: tailscaleIp || '127.0.0.1',
      port: PORT,
      token,
      name,
      useHttps: false,
      channel: 'tailscale',
    };
  }

  if (preferred === 'auto' && tailscaleIp && tunnelUrl) {
    return {
      v: 2,
      host: tailscaleIp,
      port: PORT,
      token,
      name,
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
        v: 2,
        host: parsed.hostname,
        port: parsedPort,
        token,
        name,
        useHttps,
        tunnelUrl,
        channel: 'cloudflared',
      };
    } catch {
      // fall through to loopback
    }
  }

  return {
    v: 2,
    host: '127.0.0.1',
    port: PORT,
    token,
    name,
    useHttps: false,
    channel: 'tailscale',
  };
}

function parseCloudflaredPatch(body: unknown): CloudflaredConfigPatch {
  const b = (body && typeof body === 'object' ? body : {}) as Record<string, unknown>;
  const patch: CloudflaredConfigPatch = {};
  if (typeof b.enabled === 'boolean') patch.enabled = b.enabled;
  if (b.mode === 'quick' || b.mode === 'token' || b.mode === 'external') patch.mode = b.mode;
  if (typeof b.tunnelToken === 'string') patch.tunnelToken = b.tunnelToken;
  if (typeof b.customUrl === 'string') patch.customUrl = b.customUrl;
  if (b.protocol === 'auto' || b.protocol === 'http2' || b.protocol === 'quic') patch.protocol = b.protocol;
  if (typeof b.binaryPath === 'string') patch.binaryPath = b.binaryPath;
  return patch;
}

// ---------- Public Health & Pairing Endpoints ----------

app.get('/api/health', async (_req, res) => {
  const [ts, agyVersion] = await Promise.all([getTailscaleInfo(), getAgyVersion()]);
  const cf = cloudflared.getInfo();
  res.json({
    ok: true,
    service: 'antigravity-pc-bridge',
    hostName: ts.selfHostName || os.hostname(),
    tailscaleIp: ts.selfIp,
    tailscaleAvailable: ts.available,
    cloudflaredAvailable: Boolean(cf.publicUrl) && (cf.state === 'connected' || cf.state === 'external' || cf.state === 'connecting'),
    cloudflaredUrl: cf.publicUrl,
    cloudflaredState: cf.state,
    cloudflaredMode: cf.mode,
    agyVersion,
    platform: process.platform,
    activeRuns: runner.getActiveRuns().length,
    timestamp: new Date().toISOString(),
  });
});

app.post('/api/pair/exchange', async (req, res) => {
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
  if (!auth.verifyPairingCode(code)) {
    auth.recordPairingFailure(clientKey);
    res.status(403).json({ error: 'Invalid or expired 6-digit pairing code.' });
    return;
  }

  auth.resetPairingFailures(clientKey);
  const ts = await getTailscaleInfo();
  const cf = cloudflared.getInfo();
  res.json({
    ok: true,
    token: auth.getToken(),
    hostName: ts.selfHostName || os.hostname(),
    tailscaleIp: ts.selfIp,
    port: PORT,
    cloudflaredUrl: cf.publicUrl,
    cloudflaredAvailable: Boolean(cf.publicUrl),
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

  return {
    hostName: ts.selfHostName || os.hostname(),
    port: PORT,
    tailscale: ts,
    cloudflared: cf,
    pairing: {
      code: pairing.code,
      expiresInMinutes: Math.max(1, Math.round((pairing.expiresAt - Date.now()) / 60000)),
    },
    qrChannel: qrChoice,
    qrPayload,
    qrDataUrl,
  };
}

app.get('/pair/api/state', requireDirectLocal, async (req, res) => {
  const qrChoice = typeof req.query.qrChannel === 'string' ? req.query.qrChannel : 'auto';
  res.setHeader('Cache-Control', 'no-store');
  res.json(await buildPairDashboardState(qrChoice));
});

app.post('/pair/api/pair/refresh-code', requireDirectLocal, (_req, res) => {
  res.json(auth.generatePairingCode());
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

app.get('/pair', requireDirectLocal, async (req, res) => {
  const initialState = await buildPairDashboardState(
    typeof req.query.qrChannel === 'string' ? req.query.qrChannel : 'auto'
  );
  const initialJson = JSON.stringify(initialState).replace(/</g, '\\u003c');

  res.setHeader('Content-Type', 'text/html; charset=utf-8');
  res.setHeader('Cache-Control', 'no-store');
  res.send(`<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>Antigravity Remote — 配对与通讯通道</title>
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
  label.field { display:block; margin-top:10px; font-size:12px; font-weight:600; color:var(--muted); }
  input, select { width:100%; margin-top:4px; padding:9px 12px; border-radius:12px; border:1px solid #C4C7C5; font-size:13px; font-family:inherit; background:#FFF; }
  button.btn { border:0; border-radius:999px; padding:9px 16px; font-size:13px; font-weight:600; cursor:pointer; background:var(--primary); color:#FFF; }
  button.btn:disabled { opacity:.55; cursor:not-allowed; }
  button.tonal { border:0; border-radius:999px; padding:8px 14px; font-size:12px; font-weight:600; cursor:pointer; background:var(--primary-bg); color:var(--primary); }
  button.danger { border:0; border-radius:999px; padding:8px 14px; font-size:12px; font-weight:600; cursor:pointer; background:var(--err-bg); color:var(--err); }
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
      <p class="sub">支持 <b>Tailscale 加密内网</b> 与 <b>Cloudflared 公网隧道</b> 双通道扫码连接。</p>

      <div class="seg" id="qrTabs">
        <button data-ch="auto" class="active">自动/双通道</button>
        <button data-ch="cloudflared">Cloudflared</button>
        <button data-ch="tailscale">Tailscale</button>
      </div>

      <div class="qr"><img id="qrImg" alt="Pairing QR Code" /></div>

      <div class="code-box">
        <div>
          <div class="code-label" id="codeLabel">6 位配对码</div>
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
        <div class="hint">点击下方按钮自动从 Cloudflare 官方 GitHub Releases 下载并安装到用户目录，或使用 <code>winget install Cloudflare.cloudflared</code> / <code>scoop install cloudflared</code>。</div>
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

  document.getElementById('qrImg').src = st.qrDataUrl;
  document.getElementById('pairCode').textContent = st.pairing.code;
  document.getElementById('codeLabel').textContent = '6 位配对码（约 ' + st.pairing.expiresInMinutes + ' 分钟内有效）';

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
      headers: { 'Content-Type': 'application/json' },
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

app.get('/api/status', async (_req, res) => {
  const [ts, agyVersion, models] = await Promise.all([
    getTailscaleInfo(),
    getAgyVersion(),
    listModels(),
    cloudflared.refreshBinary(),
  ]);
  const cf = cloudflared.getInfo();
  const settings = readSettings();
  res.json({
    hostName: ts.selfHostName || os.hostname(),
    agyVersion,
    platform: process.platform,
    tailscale: ts,
    cloudflared: cf,
    settings,
    workspaces: getTrustedWorkspaces(),
    activeRuns: runner.getActiveRuns(),
    modelCount: models.length,
    quota: getQuotaSummary(),
  });
});

app.get('/api/quota', async (req, res) => {
  const forceRefresh = req.query.refresh === 'true' || req.query.refresh === '1';
  res.json(await getQuotaSummaryLive({ forceRefresh }));
});

app.post('/api/uploads', (req, res) => {
  try {
    const fileName = typeof req.body?.fileName === 'string' ? req.body.fileName : 'attachment';
    const mimeType = typeof req.body?.mimeType === 'string' ? req.body.mimeType : 'application/octet-stream';
    const dataBase64 = typeof req.body?.dataBase64 === 'string' ? req.body.dataBase64 : '';
    const workspace = typeof req.body?.workspace === 'string' ? req.body.workspace : undefined;
    const saved = saveUploadedAttachment({ workspace, fileName, mimeType, dataBase64 });
    res.json({ ok: true, attachment: saved });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/tailscale', async (_req, res) => {
  res.json(await getTailscaleInfo());
});

// Cloudflared Tunnel Management Endpoints
app.get('/api/channels/cloudflared', async (_req, res) => {
  await cloudflared.refreshBinary();
  res.json(cloudflared.getInfo());
});

app.post('/api/channels/cloudflared/start', async (req, res) => {
  try {
    const patch = parseCloudflaredPatch(req.body);
    const info = await cloudflared.start(Object.keys(patch).length > 0 ? patch : undefined, 8000);
    res.json({ ok: true, cloudflared: info });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.post('/api/channels/cloudflared/stop', async (_req, res) => {
  try {
    const info = await cloudflared.stop(true);
    res.json({ ok: true, cloudflared: info });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.patch('/api/channels/cloudflared/config', async (req, res) => {
  try {
    const patch = parseCloudflaredPatch(req.body);
    const info = await cloudflared.updateConfig(patch, true);
    res.json({ ok: true, cloudflared: info });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.post('/api/pair/refresh-code', (_req, res) => {
  res.json(auth.generatePairingCode());
});

// Conversations & Transcripts & Artifacts
app.get('/api/conversations', (req, res) => {
  const query = typeof req.query.q === 'string' ? req.query.q : undefined;
  const workspace = typeof req.query.workspace === 'string' ? req.query.workspace : undefined;
  const limit = req.query.limit ? Number(req.query.limit) : 60;
  res.json({ conversations: listConversations({ query, workspace, limit }) });
});

app.get('/api/conversations/:id/messages', (req, res) => {
  res.json({
    conversationId: req.params.id,
    messages: getConversationTranscript(req.params.id),
  });
});

app.get('/api/conversations/:id/context', (req, res) => {
  res.json(getConversationContext(req.params.id));
});

app.get('/api/conversations/:id/artifacts', (req, res) => {
  res.json({
    conversationId: req.params.id,
    artifacts: listArtifacts(req.params.id),
  });
});

app.get('/api/conversations/:id/artifact', (req, res) => {
  const relPath = typeof req.query.path === 'string' ? req.query.path : '';
  const data = readArtifact(req.params.id, relPath);
  if (!data) {
    res.status(404).json({ error: 'Artifact not found' });
    return;
  }
  res.json(data);
});

// Chat / Run Control
app.post('/api/chat/send', (req, res) => {
  const prompt = typeof req.body?.prompt === 'string' ? req.body.prompt.trim() : '';
  const attachments = Array.isArray(req.body?.attachments) ? req.body.attachments : [];
  if (!prompt && attachments.length === 0) {
    res.status(400).json({ error: 'Prompt or attachments are required' });
    return;
  }
  const { runId } = runner.startRun({
    prompt,
    conversationId: typeof req.body.conversationId === 'string' ? req.body.conversationId : undefined,
    workspace: typeof req.body.workspace === 'string' ? req.body.workspace : undefined,
    model: typeof req.body.model === 'string' ? req.body.model : undefined,
    mode: req.body.mode,
    effort: req.body.effort,
    sandbox: Boolean(req.body.sandbox),
    addDirs: Array.isArray(req.body.addDirs) ? req.body.addDirs : undefined,
    skipPermissions: Boolean(req.body.skipPermissions),
    attachments,
  });
  res.json({ ok: true, runId });
});

app.post('/api/chat/abort', (req, res) => {
  const runId = typeof req.body?.runId === 'string' ? req.body.runId : '';
  const ok = runner.abortRun(runId);
  res.json({ ok });
});

app.get('/api/runs/active', (_req, res) => {
  res.json({ runs: runner.getActiveRuns() });
});

// Models, Settings, Slash Commands, Skills, MCP, Plugins
app.get('/api/models', async (req, res) => {
  const refresh = req.query.refresh === 'true';
  res.json({ models: await listModels(refresh) });
});

app.get('/api/settings', (_req, res) => {
  res.json({ settings: readSettings() });
});

app.patch('/api/settings', (req, res) => {
  try {
    const updated = updateSettings(req.body ?? {});
    res.json({ settings: updated });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/slash-commands', (_req, res) => {
  res.json({ commands: listSlashCommands() });
});

app.get('/api/skills', (_req, res) => {
  res.json({ skills: listSkills() });
});

app.get('/api/skills/:name', (req, res) => {
  const content = readSkillContent(req.params.name);
  if (!content) {
    res.status(404).json({ error: 'Skill not found' });
    return;
  }
  res.json(content);
});

app.get('/api/mcp', async (_req, res) => {
  res.json({ servers: await listMcpServers() });
});

app.post('/api/mcp/:name/toggle', async (req, res) => {
  try {
    const enabled = Boolean(req.body?.enabled);
    const output = await setMcpEnabled(req.params.name, enabled);
    res.json({ ok: true, output, servers: await listMcpServers() });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.post('/api/mcp', async (req, res) => {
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

app.delete('/api/mcp/:name', async (req, res) => {
  try {
    const output = await removeMcpServer(req.params.name);
    res.json({ ok: true, output, servers: await listMcpServers() });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/plugins', async (_req, res) => {
  res.json({ plugins: await listPlugins() });
});

app.post('/api/plugins/:name/toggle', async (req, res) => {
  try {
    const enabled = Boolean(req.body?.enabled);
    const output = await setPluginEnabled(req.params.name, enabled);
    res.json({ ok: true, output, plugins: await listPlugins() });
  } catch (err: unknown) {
    res.status(500).json({ error: String((err as Error).message || err) });
  }
});

// Workspace Files, Host Directory Browser, Trust & Git & Quick Terminal
app.get('/api/workspaces', (_req, res) => {
  res.json({ workspaces: getTrustedWorkspaces() });
});

app.post('/api/workspaces/trust', (req, res) => {
  try {
    const dirPath = typeof req.body?.path === 'string' ? req.body.path : '';
    const result = trustWorkspaceDirectory(dirPath);
    res.json(result);
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/host/directories', (req, res) => {
  try {
    const dirPath = typeof req.query.path === 'string' ? req.query.path : '';
    res.json(browseHostDirectories(dirPath));
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.post('/api/host/mkdir', (req, res) => {
  try {
    const parentPath = typeof req.body?.parentPath === 'string' ? req.body.parentPath : '';
    const name = typeof req.body?.name === 'string' ? req.body.name : '';
    const created = createHostDirectory(parentPath, name);
    res.json({ ok: true, ...created });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/workspace/files', (req, res) => {
  try {
    const workspace = String(req.query.workspace || getTrustedWorkspaces()[0] || process.cwd());
    const relPath = typeof req.query.path === 'string' ? req.query.path : '';
    const q = typeof req.query.q === 'string' ? req.query.q : '';
    const entries = q ? searchWorkspaceFiles(workspace, q) : listWorkspaceFiles(workspace, relPath);
    res.json({ workspace, path: relPath, entries });
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/workspace/file', (req, res) => {
  try {
    const workspace = String(req.query.workspace || getTrustedWorkspaces()[0] || process.cwd());
    const relPath = String(req.query.path || '');
    res.json(readWorkspaceFile(workspace, relPath));
  } catch (err: unknown) {
    res.status(400).json({ error: String((err as Error).message || err) });
  }
});

app.get('/api/workspace/git', async (req, res) => {
  const workspace = String(req.query.workspace || getTrustedWorkspaces()[0] || process.cwd());
  res.json(await getGitOverview(workspace));
});

app.post('/api/workspace/terminal', async (req, res) => {
  const workspace = String(req.body?.workspace || getTrustedWorkspaces()[0] || process.cwd());
  const command = String(req.body?.command || '').trim();
  if (!command) {
    res.status(400).json({ error: 'Command is required' });
    return;
  }
  res.json(await runQuickCommand(workspace, command));
});

// ---------- WebSocket Real-Time Streaming ----------

function attachWebSocket(server: http.Server): WebSocketServer {
  const wss = new WebSocketServer({ server, path: '/ws' });
  const aliveMap = new WeakMap<WebSocket, boolean>();

  wss.on('connection', (ws, req) => {
    const url = new URL(req.url || '/ws', 'http://localhost');
    const authHeader = req.headers.authorization;
    const bearer = authHeader?.startsWith('Bearer ') ? authHeader.slice(7).trim() : undefined;
    const token = bearer || url.searchParams.get('token') || undefined;

    if (!auth.verifyToken(token)) {
      ws.close(4001, 'Unauthorized');
      return;
    }

    aliveMap.set(ws, true);
    ws.on('pong', () => {
      aliveMap.set(ws, true);
    });

    ws.send(
      JSON.stringify({
        type: 'connected',
        activeRuns: runner.getActiveRuns(),
        timestamp: new Date().toISOString(),
      })
    );

    ws.on('message', (raw) => {
      try {
        const msg = JSON.parse(raw.toString('utf8')) as Record<string, unknown>;
        if (msg.type === 'ping') {
          aliveMap.set(ws, true);
          ws.send(JSON.stringify({ type: 'pong', ts: msg.ts ?? Date.now() }));
        } else if (msg.type === 'send_prompt' && (typeof msg.prompt === 'string' || Array.isArray(msg.attachments))) {
          runner.startRun({
            runId: typeof msg.runId === 'string' ? msg.runId : undefined,
            prompt: typeof msg.prompt === 'string' ? msg.prompt : '',
            conversationId: typeof msg.conversationId === 'string' ? msg.conversationId : undefined,
            workspace: typeof msg.workspace === 'string' ? msg.workspace : undefined,
            model: typeof msg.model === 'string' ? msg.model : undefined,
            mode: msg.mode as 'accept-edits' | 'auto' | 'plan' | undefined,
            effort: msg.effort as 'low' | 'medium' | 'high' | 'xhigh' | 'max' | undefined,
            sandbox: Boolean(msg.sandbox),
            skipPermissions: Boolean(msg.skipPermissions),
            attachments: Array.isArray(msg.attachments) ? (msg.attachments as Array<{ name: string; fullPath: string; mimeType?: string; isImage?: boolean }>) : undefined,
          });
        } else if (msg.type === 'abort' && typeof msg.runId === 'string') {
          runner.abortRun(msg.runId);
        }
      } catch {
        // ignore malformed client frame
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

  wss.on('close', () => {
    clearInterval(heartbeat);
  });

  const onStream = (ev: StreamEvent) => {
    const payload = JSON.stringify(ev);
    for (const client of wss.clients) {
      if (client.readyState === WebSocket.OPEN) {
        client.send(payload);
      }
    }
  };
  runner.on('stream', onStream);
  wss.on('close', () => {
    runner.off('stream', onStream);
  });

  return wss;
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

  const ts = await getTailscaleInfo();
  const bindHosts: string[] = ['127.0.0.1'];
  if (ts.selfIp && !bindHosts.includes(ts.selfIp)) {
    bindHosts.push(ts.selfIp);
  }
  if (process.env.AGY_BRIDGE_HOST && !bindHosts.includes(process.env.AGY_BRIDGE_HOST)) {
    bindHosts.push(process.env.AGY_BRIDGE_HOST);
  }

  const servers: http.Server[] = [];
  for (const host of bindHosts) {
    const server = http.createServer(app);
    attachWebSocket(server);
    await new Promise<void>((resolve, reject) => {
      server.once('error', reject);
      server.listen(PORT, host, () => resolve());
    });
    servers.push(server);
  }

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
  console.log(`  6-Digit Code : ${pairing.code}`);
  console.log(`  Auth Token   : ${auth.getToken()}`);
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
    await cloudflared.stop(false);
    await Promise.all(
      servers.map(
        (s) =>
          new Promise<void>((resolve) => {
            s.close(() => resolve());
          })
      )
    );
    process.exit(0);
  };

  process.once('SIGINT', () => void shutdown());
  process.once('SIGTERM', () => void shutdown());
}

start().catch((err) => {
  console.error('Fatal startup error:', err);
  process.exit(1);
});
