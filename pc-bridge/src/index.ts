import http from 'node:http';
import os from 'node:os';
import cors from 'cors';
import express from 'express';
import QRCode from 'qrcode';
import { WebSocketServer, WebSocket } from 'ws';
import { AuthManager } from './auth.js';
import { AgyRunner, type StreamEvent } from './agy-runner.js';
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
import { getTailscaleInfo } from './tailscale.js';
import { getConversationContext, getQuotaSummary } from './telemetry.js';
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

const PORT = Number(process.env.AGY_BRIDGE_PORT || 18765);
const auth = new AuthManager();
const runner = new AgyRunner();
const app = express();

app.use(cors());
app.use(express.json({ limit: '28mb' }));

// ---------- Public Health & Pairing Endpoints ----------

app.get('/api/health', async (_req, res) => {
  const [ts, agyVersion] = await Promise.all([getTailscaleInfo(), getAgyVersion()]);
  res.json({
    ok: true,
    service: 'antigravity-pc-bridge',
    hostName: ts.selfHostName || os.hostname(),
    tailscaleIp: ts.selfIp,
    tailscaleAvailable: ts.available,
    agyVersion,
    platform: process.platform,
    activeRuns: runner.getActiveRuns().length,
    timestamp: new Date().toISOString(),
  });
});

app.post('/api/pair/exchange', async (req, res) => {
  const code = typeof req.body?.code === 'string' ? req.body.code : '';
  if (!auth.verifyPairingCode(code)) {
    res.status(403).json({ error: 'Invalid or expired 6-digit pairing code.' });
    return;
  }
  const ts = await getTailscaleInfo();
  res.json({
    ok: true,
    token: auth.getToken(),
    hostName: ts.selfHostName || os.hostname(),
    tailscaleIp: ts.selfIp,
    port: PORT,
  });
});

// Localhost-only pairing dashboard page (Google Material 3 card with live QR & 6-digit code)
app.get('/pair', async (req, res) => {
  const remote = req.socket.remoteAddress || '';
  const isLocal = remote === '127.0.0.1' || remote === '::1' || remote === '::ffff:127.0.0.1';
  if (!isLocal) {
    res.status(403).send('Pairing page is only viewable directly on this PC (127.0.0.1).');
    return;
  }
  const ts = await getTailscaleInfo();
  const pairing = auth.getActivePairingCode();
  const host = ts.selfIp || '127.0.0.1';
  const payload = JSON.stringify({
    v: 1,
    host,
    port: PORT,
    token: auth.getToken(),
    name: ts.selfHostName || os.hostname(),
  });
  const qrDataUrl = await QRCode.toDataURL(payload, { width: 280, margin: 2 });
  const expiresMin = Math.max(1, Math.round((pairing.expiresAt - Date.now()) / 60000));

  res.setHeader('Content-Type', 'text/html; charset=utf-8');
  res.send(`<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>Antigravity Remote — Tailscale 配对</title>
<style>
  body { margin:0; font-family: 'Google Sans', 'Segoe UI', system-ui, sans-serif; background:#F8FAFD; color:#1F1F1F; display:flex; min-height:100vh; align-items:center; justify-content:center; padding:24px; }
  .card { background:#FFFFFF; border-radius:28px; padding:32px; max-width:440px; width:100%; box-shadow:0 4px 24px rgba(11,87,208,0.08); border:1px solid #E1E3E1; text-align:center; }
  .badge { display:inline-flex; align-items:center; gap:8px; background:#E8F0FE; color:#0B57D0; font-weight:600; font-size:13px; padding:6px 14px; border-radius:999px; margin-bottom:16px; }
  h1 { margin:0 0 8px; font-size:24px; font-weight:600; }
  p { margin:0 0 20px; color:#5F6368; font-size:14px; line-height:1.5; }
  .qr { background:#F0F4F9; padding:18px; border-radius:24px; display:inline-block; margin-bottom:20px; }
  .qr img { display:block; border-radius:12px; }
  .code-box { background:#F0F4F9; border-radius:18px; padding:14px 18px; margin-bottom:14px; }
  .code-label { font-size:12px; color:#5F6368; margin-bottom:4px; }
  .code { font-size:32px; font-weight:700; letter-spacing:8px; color:#0B57D0; font-family: ui-monospace, Consolas, monospace; }
  .meta { font-size:13px; color:#444746; background:#F8FAFD; border-radius:14px; padding:12px; text-align:left; font-family: ui-monospace, Consolas, monospace; }
  .meta div { margin:4px 0; word-break:break-all; }
</style>
</head>
<body>
  <div class="card">
    <div class="badge">Tailscale Encrypted Bridge</div>
    <h1>连接 Antigravity 手机端</h1>
    <p>打开手机上的 <b>Antigravity Remote</b>，扫描下方二维码，或输入 Tailscale IP 与 6 位配对码。</p>
    <div class="qr"><img src="${qrDataUrl}" alt="Pairing QR Code" /></div>
    <div class="code-box">
      <div class="code-label">6 位配对码（约 ${expiresMin} 分钟内有效）</div>
      <div class="code">${pairing.code}</div>
    </div>
    <div class="meta">
      <div><b>主机:</b> ${ts.selfHostName || os.hostname()}</div>
      <div><b>Tailscale IP:</b> ${host}:${PORT}</div>
      <div><b>状态:</b> ${ts.available ? 'Tailscale 在线' : '未检测到 Tailscale，仅本机监听'}</div>
    </div>
  </div>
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
  ]);
  const settings = readSettings();
  res.json({
    hostName: ts.selfHostName || os.hostname(),
    agyVersion,
    platform: process.platform,
    tailscale: ts,
    settings,
    workspaces: getTrustedWorkspaces(),
    activeRuns: runner.getActiveRuns(),
    modelCount: models.length,
    quota: getQuotaSummary(),
  });
});

app.get('/api/quota', (_req, res) => {
  res.json(getQuotaSummary());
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
  wss.on('connection', (ws, req) => {
    const url = new URL(req.url || '/ws', 'http://localhost');
    const authHeader = req.headers.authorization;
    const bearer = authHeader?.startsWith('Bearer ') ? authHeader.slice(7).trim() : undefined;
    const token = bearer || url.searchParams.get('token') || undefined;

    if (!auth.verifyToken(token)) {
      ws.close(4001, 'Unauthorized');
      return;
    }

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

  runner.on('stream', (ev: StreamEvent) => {
    const payload = JSON.stringify(ev);
    for (const client of wss.clients) {
      if (client.readyState === WebSocket.OPEN) {
        client.send(payload);
      }
    }
  });

  return wss;
}

// ---------- Startup: Bind ONLY to Tailscale Interface + Loopback ----------

async function start() {
  const ts = await getTailscaleInfo();
  const bindHosts: string[] = ['127.0.0.1'];
  if (ts.selfIp && !bindHosts.includes(ts.selfIp)) {
    bindHosts.push(ts.selfIp);
  }
  if (process.env.AGY_BRIDGE_HOST && !bindHosts.includes(process.env.AGY_BRIDGE_HOST)) {
    bindHosts.push(process.env.AGY_BRIDGE_HOST);
  }

  for (const host of bindHosts) {
    const server = http.createServer(app);
    attachWebSocket(server);
    await new Promise<void>((resolve, reject) => {
      server.once('error', reject);
      server.listen(PORT, host, () => resolve());
    });
  }

  const pairing = auth.getActivePairingCode();
  const primaryHost = ts.selfIp || '127.0.0.1';
  const qrPayload = JSON.stringify({
    v: 1,
    host: primaryHost,
    port: PORT,
    token: auth.getToken(),
    name: ts.selfHostName || os.hostname(),
  });

  console.log('\n==============================================================');
  console.log('  ANTIGRAVITY REMOTE — PC BRIDGE (TAILSCALE SECURED)');
  console.log('==============================================================');
  console.log(`  Host Name    : ${ts.selfHostName || os.hostname()}`);
  console.log(`  Tailscale IP : ${ts.selfIp ?? 'Not detected (loopback only)'}`);
  console.log(`  Bound Addrs  : ${bindHosts.map((h) => `${h}:${PORT}`).join(', ')}`);
  console.log(`  Pairing Page : http://127.0.0.1:${PORT}/pair`);
  console.log(`  6-Digit Code : ${pairing.code}`);
  console.log(`  Auth Token   : ${auth.getToken()}`);
  console.log('==============================================================\n');

  try {
    const asciiQr = await QRCode.toString(qrPayload, { type: 'terminal', small: true });
    console.log(asciiQr);
  } catch {
    // ignore terminal QR error
  }
}

start().catch((err) => {
  console.error('Fatal startup error:', err);
  process.exit(1);
});
