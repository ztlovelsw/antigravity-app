import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { PassThrough } from 'node:stream';
import test from 'node:test';
import { WebSocket } from 'ws';
import { AgyRunner } from '../src/agy-runner.js';
import { AuthManager } from '../src/auth.js';
import { CloudflaredManager } from '../src/cloudflared.js';
import { createBridgeRuntime } from '../src/index.js';
import { parseWsClientFrame } from '../src/schemas.js';
import { SecurityPolicyManager } from '../src/security.js';
import {
  AttachmentStore,
  openWorkspaceFileForStreaming,
  searchWorkspaceFiles,
} from '../src/workspace.js';

function makeTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

async function startHttpServer(handler: http.RequestListener): Promise<{ server: http.Server; baseUrl: string }> {
  const server = http.createServer(handler);
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', () => resolve()));
  const addr = server.address();
  assert.ok(addr && typeof addr === 'object');
  return { server, baseUrl: `http://127.0.0.1:${addr.port}` };
}

async function closeServer(server: http.Server): Promise<void> {
  await new Promise<void>((resolve) => {
    server.close(() => resolve());
    server.closeAllConnections?.();
  });
}

function connectWs(url: string, token: string): Promise<{ ws: WebSocket; messages: Array<Record<string, unknown>> }> {
  return new Promise((resolve, reject) => {
    const messages: Array<Record<string, unknown>> = [];
    const ws = new WebSocket(url, {
      headers: { Authorization: `Bearer ${token}` },
    });
    ws.on('message', (data) => {
      try {
        messages.push(JSON.parse(data.toString('utf8')) as Record<string, unknown>);
      } catch {
        // ignore
      }
    });
    ws.once('open', () => resolve({ ws, messages }));
    ws.once('error', reject);
  });
}

async function waitFor(predicate: () => boolean, timeoutMs = 2000): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (!predicate()) {
    if (Date.now() > deadline) {
      throw new Error('Timed out waiting for condition');
    }
    await new Promise((r) => setTimeout(r, 15));
  }
}

test('parseWsClientFrame: validates envelope object and string type', () => {
  assert.equal(parseWsClientFrame('null').ok, false);
  assert.equal(parseWsClientFrame('123').ok, false);
  assert.equal(parseWsClientFrame('[]').ok, false);
  assert.equal(parseWsClientFrame('"hi"').ok, false);
  assert.equal(parseWsClientFrame('{}').ok, false);
  assert.equal(parseWsClientFrame('{"type":42}').ok, false);
  assert.equal(parseWsClientFrame('{bad').ok, false);

  const valid = parseWsClientFrame('{"type":"ping","ts":1}');
  assert.equal(valid.ok, true);
});

test('AuthManager P1-02/P2-01: write failure keeps revocation state consistent; corrupted auth file does not reinstate env token', () => {
  const dir = makeTempDir('agy-legacy-revoke-');
  const corruptDir = makeTempDir('agy-auth-corrupt-');
  const failWriteDir = makeTempDir('agy-auth-failwrite-');
  try {
    const oldToken = 'legacy-secret-token-123456';
    const auth1 = new AuthManager({ stateDir: dir, legacyEnvToken: oldToken });
    assert.equal(auth1.hasLegacyToken(), true);
    assert.equal(auth1.authenticateToken(oldToken)?.isLegacy, true);

    assert.equal(auth1.revokeLegacyToken(), true);
    assert.equal(auth1.hasLegacyToken(), false);
    assert.equal(auth1.authenticateToken(oldToken), null);

    // Restart with the exact same AGY_BRIDGE_TOKEN: remains revoked
    const auth2 = new AuthManager({ stateDir: dir, legacyEnvToken: oldToken });
    assert.equal(auth2.hasLegacyToken(), false);
    assert.equal(auth2.authenticateToken(oldToken), null);

    // Restart with a rotated AGY_BRIDGE_TOKEN: accepted
    const newToken = 'rotated-secret-token-987654';
    const auth3 = new AuthManager({ stateDir: dir, legacyEnvToken: newToken });
    assert.equal(auth3.hasLegacyToken(), true);
    assert.equal(auth3.authenticateToken(newToken)?.isLegacy, true);
    assert.equal(auth3.authenticateToken(oldToken), null);

    // Corrupted bridge-auth.json must NOT reinstate AGY_BRIDGE_TOKEN and must not overwrite corrupt file
    const corruptFile = path.join(corruptDir, 'bridge-auth.json');
    fs.writeFileSync(corruptFile, '{not-valid-json', 'utf8');
    const authCorrupt = new AuthManager({ stateDir: corruptDir, legacyEnvToken: oldToken });
    assert.equal(authCorrupt.hasLegacyToken(), false);
    assert.equal(authCorrupt.authenticateToken(oldToken), null);
    assert.equal(fs.readFileSync(corruptFile, 'utf8'), '{not-valid-json');

    // Valid JSON with malformed revokedLegacyTokenHashes (non-array or invalid hash entry) must fail closed
    const badHashArrayPayload = JSON.stringify({
      createdAt: new Date().toISOString(),
      devices: [],
      revokedLegacyTokenHashes: ['not-a-valid-sha256'],
    });
    fs.writeFileSync(corruptFile, badHashArrayPayload, 'utf8');
    const authBadEntry = new AuthManager({ stateDir: corruptDir, legacyEnvToken: oldToken });
    assert.equal(authBadEntry.hasLegacyToken(), false);
    assert.equal(authBadEntry.authenticateToken(oldToken), null);
    assert.equal(fs.readFileSync(corruptFile, 'utf8'), badHashArrayPayload);

    const badHashTypePayload = JSON.stringify({
      createdAt: new Date().toISOString(),
      devices: [],
      revokedLegacyTokenHashes: 'corrupt-string',
    });
    fs.writeFileSync(corruptFile, badHashTypePayload, 'utf8');
    const authBadType = new AuthManager({ stateDir: corruptDir, legacyEnvToken: oldToken });
    assert.equal(authBadType.hasLegacyToken(), false);
    assert.equal(authBadType.authenticateToken(oldToken), null);
    assert.throws(() => authBadType.issueDeviceToken('Phone', ['chat']), /corrupted auth store/i);
    assert.equal(fs.readFileSync(corruptFile, 'utf8'), badHashTypePayload);

    // Write failure during revokeDevice / revokeLegacyToken must not mutate in-memory state or emit revocation
    const authFail = new AuthManager({ stateDir: failWriteDir, legacyEnvToken: oldToken });
    const issued = authFail.issueDeviceToken('Phone', ['chat']);
    let revokedEvents = 0;
    authFail.onRevoked(() => {
      revokedEvents += 1;
    });
    // Replace bridge-auth.json with a directory so fs.renameSync fails on both Windows and POSIX
    const authFailPath = path.join(failWriteDir, 'bridge-auth.json');
    fs.unlinkSync(authFailPath);
    fs.mkdirSync(authFailPath);

    assert.throws(() => authFail.revokeDevice(issued.deviceId));
    assert.equal(authFail.listDevices().length, 1);
    assert.ok(authFail.authenticateToken(issued.token) !== null);
    assert.equal(revokedEvents, 0);

    assert.throws(() => authFail.revokeLegacyToken());
    assert.equal(authFail.hasLegacyToken(), true);
    assert.ok(authFail.authenticateToken(oldToken) !== null);
    assert.equal(revokedEvents, 0);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
    fs.rmSync(corruptDir, { recursive: true, force: true });
    fs.rmSync(failWriteDir, { recursive: true, force: true });
  }
});

test('AttachmentStore P2-02: enforces concurrent upload quota, preserves .tmp user files and committed files on failure, and reconciles disk files on restart', async () => {
  const dir = makeTempDir('agy-att-quota-');
  try {
    const store1 = new AttachmentStore({
      rootDir: dir,
      maxFileBytes: 600,
      maxTotalBytes: 800,
      ttlMs: 60_000,
    });

    // Two concurrent streams of 500 bytes each against 800-byte total quota:
    // the second must fail cleanly without exceeding aggregate quota and clean its staging file.
    const slowStream1 = new PassThrough();
    const slowStream2 = new PassThrough();

    const p1 = store1.saveStream({
      deviceId: 'dev-1',
      workspaceId: 'ws-1',
      fileName: 'a.bin',
      stream: slowStream1,
    });
    const p2 = store1.saveStream({
      deviceId: 'dev-1',
      workspaceId: 'ws-1',
      fileName: 'b.bin',
      stream: slowStream2,
    });

    slowStream1.write(Buffer.alloc(500, 1));
    await new Promise((r) => setTimeout(r, 15));
    slowStream2.write(Buffer.alloc(500, 2));

    slowStream1.end();
    slowStream2.end();

    const results = await Promise.allSettled([p1, p2]);
    const fulfilled = results.filter((r) => r.status === 'fulfilled');
    const rejected = results.filter((r) => r.status === 'rejected');
    assert.equal(fulfilled.length, 1);
    assert.equal(rejected.length, 1);
    assert.equal(store1.getInFlightReservedBytes(), 0);
    assert.ok(store1.getTrackedDiskBytes() <= 800);

    // Save a legitimate user file ending with .tmp and ensure committed files are NOT evicted by a failing upload with large expectedBytes
    const userTmpRec = store1.saveBase64({
      deviceId: 'dev-1',
      workspaceId: 'ws-1',
      fileName: 'notes.tmp',
      dataBase64: Buffer.alloc(200, 7).toString('base64'),
    });
    assert.ok(fs.existsSync(userTmpRec.fullPath));

    // A stream with unverified expectedBytes=500 that aborts mid-stream must NOT evict committed files!
    const abortStream = new PassThrough();
    const abortPromise = store1.saveStream({
      deviceId: 'dev-1',
      workspaceId: 'ws-1',
      fileName: 'aborted.bin',
      stream: abortStream,
      expectedBytes: 500,
    });
    abortStream.write(Buffer.alloc(100, 3));
    await new Promise((r) => setTimeout(r, 15));
    abortStream.destroy(new Error('client disconnected'));
    await assert.rejects(abortPromise);
    assert.equal(store1.getInFlightReservedBytes(), 0);
    assert.equal(fs.existsSync(userTmpRec.fullPath), true, 'committed file must NOT be evicted by failed upload');

    // Ensure .staging has no leftover files
    const stagingDir = path.join(dir, '.staging');
    const stagingFiles = fs.existsSync(stagingDir) ? fs.readdirSync(stagingDir) : [];
    assert.equal(stagingFiles.length, 0);

    // Restart with existing disk files: notes.tmp is preserved unless evicted by smaller quota
    const store2 = new AttachmentStore({
      rootDir: dir,
      maxFileBytes: 600,
      maxTotalBytes: 800,
      ttlMs: 60_000,
    });
    assert.equal(fs.existsSync(userTmpRec.fullPath), true, 'committed .tmp user file must survive restart reconciliation');
    assert.ok(store2.getTrackedDiskBytes() <= 800);

    const store3 = new AttachmentStore({
      rootDir: dir,
      maxFileBytes: 600,
      maxTotalBytes: 400,
      ttlMs: 60_000,
    });
    assert.ok(store3.getTrackedDiskBytes() <= 400);

    // P2-02: Failed eviction unlink must reject new saveBase64 / saveStream with 413, delete new file, and stay within quota
    const evictionFailDir = makeTempDir('agy-att-evict-fail-');
    try {
      const storeFail = new AttachmentStore({
        rootDir: evictionFailDir,
        maxFileBytes: 500,
        maxTotalBytes: 500,
        ttlMs: 60_000,
      });
      const kept = storeFail.saveBase64({
        deviceId: 'dev-1',
        workspaceId: 'ws-1',
        fileName: 'locked.bin',
        dataBase64: Buffer.alloc(350, 9).toString('base64'),
      });
      assert.equal(storeFail.getTrackedDiskBytes(), 350);

      const origUnlinkSync = fs.unlinkSync;
      (fs as { unlinkSync: typeof fs.unlinkSync }).unlinkSync = (p: fs.PathLike) => {
        if (String(p) === kept.fullPath) {
          const eperm = new Error('EPERM: locked file') as NodeJS.ErrnoException;
          eperm.code = 'EPERM';
          throw eperm;
        }
        return origUnlinkSync(p);
      };
      try {
        assert.throws(
          () =>
            storeFail.saveBase64({
              deviceId: 'dev-1',
              workspaceId: 'ws-1',
              fileName: 'overflow-b64.bin',
              dataBase64: Buffer.alloc(300, 10).toString('base64'),
            }),
          (err: unknown) => (err as { statusCode?: number }).statusCode === 413
        );
        assert.equal(storeFail.getTrackedDiskBytes(), 350);
        assert.equal(storeFail.getInFlightReservedBytes(), 0);

        const streamOverflow = new PassThrough();
        const streamOverflowP = storeFail.saveStream({
          deviceId: 'dev-1',
          workspaceId: 'ws-1',
          fileName: 'overflow-stream.bin',
          stream: streamOverflow,
        });
        streamOverflow.end(Buffer.alloc(300, 11));
        await assert.rejects(
          streamOverflowP,
          (err: unknown) => (err as { statusCode?: number }).statusCode === 413
        );
        assert.equal(storeFail.getTrackedDiskBytes(), 350);
        assert.equal(storeFail.getInFlightReservedBytes(), 0);
        const failStaging = fs.readdirSync(path.join(evictionFailDir, '.staging'));
        assert.equal(failStaging.length, 0);
        const scopedFiles = fs.readdirSync(path.dirname(kept.fullPath));
        assert.deepEqual(scopedFiles, [path.basename(kept.fullPath)]);
      } finally {
        (fs as { unlinkSync: typeof fs.unlinkSync }).unlinkSync = origUnlinkSync;
      }
    } finally {
      fs.rmSync(evictionFailDir, { recursive: true, force: true });
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('searchWorkspaceFiles P2-04: enforces visit budget, containment, and mid-traversal AbortSignal', async () => {
  const root = makeTempDir('agy-search-');
  try {
    const ws = path.join(root, 'ws');
    const outside = path.join(root, 'outside');
    fs.mkdirSync(ws, { recursive: true });
    fs.mkdirSync(outside, { recursive: true });
    fs.writeFileSync(path.join(outside, 'secret-match.txt'), 'secret');
    for (let i = 0; i < 15; i += 1) {
      fs.writeFileSync(path.join(ws, `item-${i}.txt`), `body ${i}`);
    }
    const deepDir = path.join(ws, 'deep');
    fs.mkdirSync(deepDir, { recursive: true });
    for (let i = 0; i < 40; i += 1) {
      const sub = path.join(deepDir, `sub-${i}`);
      fs.mkdirSync(sub, { recursive: true });
      fs.writeFileSync(path.join(sub, `nested-${i}.txt`), `nested ${i}`);
    }
    try {
      fs.symlinkSync(outside, path.join(ws, 'escape-dir'), process.platform === 'win32' ? 'junction' : 'dir');
    } catch {
      // ignore if symlink creation requires elevation
    }

    const budgeted = await searchWorkspaceFiles(ws, 'item', 60, { maxVisitedEntries: 5 });
    assert.ok(budgeted.length <= 5);

    const noEscape = await searchWorkspaceFiles(ws, 'secret-match', 60);
    assert.equal(noEscape.length, 0);

    // Pre-aborted signal
    const acPre = new AbortController();
    acPre.abort();
    await assert.rejects(
      () => searchWorkspaceFiles(ws, 'item', 60, { signal: acPre.signal }),
      (err: Error) => err.name === 'AbortError'
    );

    // Mid-traversal abort
    const acMid = new AbortController();
    const searchPromise = searchWorkspaceFiles(ws, 'nested', 60, { signal: acMid.signal });
    setTimeout(() => acMid.abort(), 1);
    await assert.rejects(
      () => searchPromise,
      (err: Error) => err.name === 'AbortError'
    );
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('Bridge Integration P1-01..P1-04: WS validation, revocation across listeners, scope enforcement, cloudflared binaryPath restriction, raw FD streaming', { timeout: 8000 }, async () => {
  const root = makeTempDir('agy-int-');
  const wsDir = path.join(root, 'workspace');
  fs.mkdirSync(wsDir, { recursive: true });
  fs.writeFileSync(path.join(wsDir, 'sample.txt'), '0123456789abcdef', 'utf8');

  const auth = new AuthManager({ stateDir: path.join(root, 'auth'), legacyEnvToken: 'legacy-token-abcdef123456' });
  const security = new SecurityPolicyManager({ stateDir: path.join(root, 'sec') });
  const runner = new AgyRunner();
  const testStore = new AttachmentStore({
    rootDir: path.join(root, 'uploads'),
    maxFileBytes: 512,
    maxTotalBytes: 800,
    ttlMs: 60_000,
  });
  const detectedConfiguredPaths: Array<string | undefined> = [];
  const spawnedBins: string[] = [];
  const cloudflared = new CloudflaredManager(18765, {}, {
    stateDir: path.join(root, 'cf'),
    detectBinaryFn: async (configuredPath) => {
      detectedConfiguredPaths.push(configuredPath);
      return { installed: true, binaryPath: configuredPath || '/safe/cloudflared', version: '2025.4.0' };
    },
    spawnFn: ((bin: string) => {
      spawnedBins.push(bin);
      const p = new EventEmitter() as unknown as import('node:child_process').ChildProcessWithoutNullStreams;
      (p as unknown as { pid: number }).pid = 9999;
      const stderrStream = new PassThrough();
      (p as unknown as { stdout: PassThrough }).stdout = new PassThrough();
      (p as unknown as { stderr: PassThrough }).stderr = stderrStream;
      (p as unknown as { stdin: PassThrough }).stdin = new PassThrough();
      (p as unknown as { kill: () => boolean }).kill = () => {
        queueMicrotask(() => {
          p.emit('exit', 0, 'SIGTERM');
          p.emit('close', 0, 'SIGTERM');
        });
        return true;
      };
      queueMicrotask(() => {
        stderrStream.write('https://test-tunnel.trycloudflare.com\nRegistered tunnel connection\n');
      });
      return p;
    }) as unknown as typeof import('node:child_process').spawn,
  });

  const abortedRuns: string[] = [];
  runner.abortRun = (runId: string) => {
    abortedRuns.push(runId);
    return runId === 'run-active-1';
  };
  runner.getActiveRuns = () => [
    {
      runId: 'run-active-1',
      workspace: wsDir,
      startedAt: new Date().toISOString(),
      title: 'Test run',
      phase: 'thinking',
    },
  ];

  const openedHandleCloseCounts: number[] = [];
  let delayNextOpenResolve: (() => void) | null = null;
  const wrappedOpenFileForStreaming: typeof openWorkspaceFileForStreaming = async (wsPath, relPath) => {
    if (delayNextOpenResolve) {
      await new Promise<void>((resolve) => {
        const done = delayNextOpenResolve!;
        delayNextOpenResolve = null;
        setTimeout(() => {
          done();
          resolve();
        }, 40);
      });
    }
    const opened = await openWorkspaceFileForStreaming(wsPath, relPath);
    const idx = openedHandleCloseCounts.length;
    openedHandleCloseCounts.push(0);
    const origClose = opened.handle.close.bind(opened.handle);
    opened.handle.close = async () => {
      openedHandleCloseCounts[idx] += 1;
      return origClose();
    };
    return opened;
  };

  const runtime = createBridgeRuntime({
    auth,
    security,
    runner,
    cloudflared,
    attachmentStore: testStore,
    openFileForStreaming: wrappedOpenFileForStreaming,
    desktopHostToken: 'desktop-host-token-123456',
    resolveWorkspace: () => ({ id: 'ws-test', name: 'workspace', path: wsDir }),
  });

  const s1 = await startHttpServer(runtime.app);
  const s2 = await startHttpServer(runtime.app);
  const wss1 = runtime.attachWebSocket(s1.server);
  const wss2 = runtime.attachWebSocket(s2.server);

  const chatCred = auth.issueDeviceToken('Chat Device', ['chat', 'files', 'config']);
  const filesOnlyCred = auth.issueDeviceToken('Files Only Device', ['files', 'config']);

  try {
    // 1. P1-01: WS malformed & non-object frames do not crash server; /api/ping stays healthy
    const wsChat = await connectWs(s1.baseUrl.replace('http://', 'ws://') + '/ws', chatCred.token);
    await waitFor(() => wsChat.messages.some((m) => m.type === 'connected'));
    const connectedChat = wsChat.messages.find((m) => m.type === 'connected')!;
    assert.equal((connectedChat.activeRuns as unknown[]).length, 1);

    for (const badFrame of ['null', '123', '[]', '"hi"', '{}', '{"type":"unknown_xyz"}', '{broken']) {
      wsChat.ws.send(badFrame);
    }
    await waitFor(() => wsChat.messages.filter((m) => m.type === 'error').length >= 7);
    const pingRes = await fetch(`${s1.baseUrl}/api/ping`, {
      headers: { Authorization: `Bearer ${chatCred.token}` },
    });
    assert.equal(pingRes.status, 200);

    // 1b. P1-01: Raw WebSocket protocol/receiver error (invalid opcode frame) does not crash the server
    let rawWsUpgraded = false;
    await new Promise<void>((resolve, reject) => {
      const u = new URL(s1.baseUrl);
      let settled = false;
      const timer = setTimeout(() => {
        if (settled) return;
        settled = true;
        rawSock.destroy();
        reject(new Error('Timed out waiting for malformed WS socket close'));
      }, 2000);
      const finish = (err?: Error) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        if (err) reject(err);
        else resolve();
      };
      const rawSock = net.connect(Number(u.port), u.hostname, () => {
        const key = Buffer.from('test-ws-key-1234').toString('base64');
        rawSock.write(
          `GET /ws HTTP/1.1\r\nHost: ${u.host}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: ${key}\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer ${chatCred.token}\r\n\r\n`
        );
      });
      let handshakeBuf = '';
      rawSock.on('data', (chunk) => {
        if (!rawWsUpgraded) {
          handshakeBuf += chunk.toString('utf8');
          if (handshakeBuf.includes('101 Switching Protocols')) {
            rawWsUpgraded = true;
            // Send masked frame with reserved invalid opcode 0x0F -> triggers ws receiver RangeError
            rawSock.write(Buffer.from([0x8f, 0x80, 0x00, 0x00, 0x00, 0x00]));
          }
        }
      });
      rawSock.once('close', () => {
        if (!rawWsUpgraded) {
          finish(new Error('Expected 101 Switching Protocols upgrade before socket close'));
        } else {
          finish();
        }
      });
      rawSock.once('error', () => {
        if (!rawWsUpgraded) {
          finish(new Error('Expected 101 Switching Protocols upgrade before socket error'));
        } else {
          finish();
        }
      });
    });
    assert.equal(rawWsUpgraded, true);
    const pingAfterProtoErr = await fetch(`${s1.baseUrl}/api/ping`, {
      headers: { Authorization: `Bearer ${chatCred.token}` },
    });
    assert.equal(pingAfterProtoErr.status, 200);
    const wsAfterProtoErr = await connectWs(s1.baseUrl.replace('http://', 'ws://') + '/ws', chatCred.token);
    await waitFor(() => wsAfterProtoErr.messages.some((m) => m.type === 'connected'));

    // 1c. P1-07: WS abort_ack returns consistent { ok, accepted }
    wsAfterProtoErr.ws.send(JSON.stringify({ type: 'abort', runId: 'run-active-1' }));
    await waitFor(() => wsAfterProtoErr.messages.some((m) => m.type === 'abort_ack' && m.runId === 'run-active-1'));
    const validAbortAck = wsAfterProtoErr.messages.find((m) => m.type === 'abort_ack' && m.runId === 'run-active-1')!;
    assert.equal(validAbortAck.ok, true);
    assert.equal(validAbortAck.accepted, true);

    wsAfterProtoErr.ws.send(JSON.stringify({ type: 'abort', runId: 'run-unknown-999' }));
    await waitFor(() => wsAfterProtoErr.messages.some((m) => m.type === 'abort_ack' && m.runId === 'run-unknown-999'));
    const unknownAbortAck = wsAfterProtoErr.messages.find((m) => m.type === 'abort_ack' && m.runId === 'run-unknown-999')!;
    assert.equal(unknownAbortAck.ok, false);
    assert.equal(unknownAbortAck.accepted, false);
    wsAfterProtoErr.ws.close();
    abortedRuns.length = 0;

    // 2. P1-02: Scope enforcement (filesOnlyCred lacks chat scope)
    const wsNoChat = await connectWs(s2.baseUrl.replace('http://', 'ws://') + '/ws', filesOnlyCred.token);
    await waitFor(() => wsNoChat.messages.some((m) => m.type === 'connected'));
    const connectedNoChat = wsNoChat.messages.find((m) => m.type === 'connected')!;
    assert.deepEqual(connectedNoChat.activeRuns, [], 'non-chat device must not receive activeRuns snapshot');

    // Stream event must go to wsChat only, not wsNoChat
    runner.emit('stream', {
      type: 'text_delta',
      runId: 'run-active-1',
      text: 'secret delta',
      timestamp: new Date().toISOString(),
    });
    await waitFor(() => wsChat.messages.some((m) => m.type === 'text_delta'));
    await new Promise((r) => setTimeout(r, 40));
    assert.equal(wsNoChat.messages.some((m) => m.type === 'text_delta'), false);

    // Abort from non-chat device is rejected
    wsNoChat.ws.send(JSON.stringify({ type: 'abort', runId: 'run-active-1' }));
    await waitFor(() => wsNoChat.messages.some((m) => m.type === 'abort_ack'));
    const abortAck = wsNoChat.messages.find((m) => m.type === 'abort_ack')!;
    assert.equal(abortAck.accepted, false);
    assert.equal(abortedRuns.length, 0);

    // 3. P1-02: Device revocation closes open WS connections across ALL listeners
    const wsChatOnS2 = await connectWs(s2.baseUrl.replace('http://', 'ws://') + '/ws', chatCred.token);
    await waitFor(() => wsChatOnS2.messages.some((m) => m.type === 'connected'));

    let closed1 = false;
    let closed2 = false;
    wsChat.ws.once('close', (code) => {
      if (code === 4001) closed1 = true;
    });
    wsChatOnS2.ws.once('close', (code) => {
      if (code === 4001) closed2 = true;
    });

    const revokeRes = await fetch(`${s1.baseUrl}/pair/api/devices/${chatCred.deviceId}/revoke`, {
      method: 'POST',
      headers: {
        Host: new URL(s1.baseUrl).host,
        'X-Bridge-Desktop-Token': 'desktop-host-token-123456',
      },
    });
    assert.equal(revokeRes.status, 200);
    await waitFor(() => closed1 && closed2);

    // Legacy token WS revocation across listeners
    const wsLegacy = await connectWs(s1.baseUrl.replace('http://', 'ws://') + '/ws', 'legacy-token-abcdef123456');
    await waitFor(() => wsLegacy.messages.some((m) => m.type === 'connected'));
    let legacyClosed = false;
    wsLegacy.ws.once('close', (code) => {
      if (code === 4001) legacyClosed = true;
    });
    const revokeLegRes = await fetch(`${s2.baseUrl}/pair/api/devices/revoke-legacy`, {
      method: 'POST',
      headers: {
        Host: new URL(s2.baseUrl).host,
        'X-Bridge-Desktop-Token': 'desktop-host-token-123456',
      },
    });
    assert.equal(revokeLegRes.status, 200);
    await waitFor(() => legacyClosed);

    // 4. P1-03: Remote cloudflared routes reject binaryPath; local routes accept it
    const remoteCfgRes = await fetch(`${s1.baseUrl}/api/channels/cloudflared/config`, {
      method: 'PATCH',
      headers: {
        Authorization: `Bearer ${filesOnlyCred.token}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ mode: 'quick', binaryPath: '/tmp/evil' }),
    });
    assert.equal(remoteCfgRes.status, 403);

    const remoteStartRes = await fetch(`${s1.baseUrl}/api/channels/cloudflared/start`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${filesOnlyCred.token}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ binaryPath: '/tmp/evil' }),
    });
    assert.equal(remoteStartRes.status, 403);

    // Local /pair/api/cloudflared/config + start works and passes exact binaryPath to detect and spawn
    const localCfgRes = await fetch(`${s1.baseUrl}/pair/api/cloudflared/config`, {
      method: 'POST',
      headers: {
        Host: new URL(s1.baseUrl).host,
        'X-Bridge-Desktop-Token': 'desktop-host-token-123456',
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ mode: 'quick', binaryPath: '/local/custom/cloudflared' }),
    });
    assert.equal(localCfgRes.status, 200);

    const localStartRes = await fetch(`${s1.baseUrl}/pair/api/cloudflared/start`, {
      method: 'POST',
      headers: {
        Host: new URL(s1.baseUrl).host,
        'X-Bridge-Desktop-Token': 'desktop-host-token-123456',
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ mode: 'quick' }),
    });
    assert.equal(localStartRes.status, 200);
    assert.ok(detectedConfiguredPaths.includes('/local/custom/cloudflared'));
    assert.ok(spawnedBins.includes('/local/custom/cloudflared'));

    // 4b. P2-02: Rejected HTTP /api/uploads/stream returns clean JSON 413, zero leaked quota, preserves committed files
    const uploadCred = auth.issueDeviceToken('Upload Device', ['chat']);
    const okUploadRes = await fetch(`${s1.baseUrl}/api/uploads/stream`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${uploadCred.token}`,
        'X-File-Name': 'kept.bin',
        'Content-Type': 'application/octet-stream',
      },
      body: Buffer.alloc(300, 0x22),
    });
    assert.equal(okUploadRes.status, 200);
    const okUploadJson = (await okUploadRes.json()) as { ok: boolean; attachment: { id: string; fullPath: string } };
    assert.equal(okUploadJson.ok, true);
    assert.ok(fs.existsSync(okUploadJson.attachment.fullPath));

    const oversizedUploadRes = await fetch(`${s1.baseUrl}/api/uploads/stream`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${uploadCred.token}`,
        'X-File-Name': 'too-big.bin',
        'Content-Type': 'application/octet-stream',
      },
      body: Buffer.alloc(700, 0x33),
    });
    assert.equal(oversizedUploadRes.status, 413);
    const oversizedJson = (await oversizedUploadRes.json()) as { error?: string };
    assert.ok(typeof oversizedJson.error === 'string' && oversizedJson.error.length > 0);
    assert.equal(testStore.getInFlightReservedBytes(), 0);
    assert.equal(fs.existsSync(okUploadJson.attachment.fullPath), true, 'committed file must remain after rejected HTTP upload');

    // 4c. P2-02: Chunked transfer encoding (no Content-Length) exceeding quota mid-body returns clean JSON 413, zero leaked inFlightBytes, preserves committed files
    const chunkedResult = await new Promise<{ status: number; body: string }>((resolve, reject) => {
      const u = new URL(s1.baseUrl);
      const req = http.request(
        {
          method: 'POST',
          hostname: u.hostname,
          port: Number(u.port),
          path: '/api/uploads/stream',
          headers: {
            Authorization: `Bearer ${uploadCred.token}`,
            'X-File-Name': 'chunked-too-big.bin',
            'Content-Type': 'application/octet-stream',
            'Transfer-Encoding': 'chunked',
          },
        },
        (res) => {
          const chunks: Buffer[] = [];
          res.on('data', (c) => chunks.push(c as Buffer));
          res.once('end', () => {
            resolve({
              status: res.statusCode ?? 0,
              body: Buffer.concat(chunks).toString('utf8'),
            });
          });
        }
      );
      req.once('error', reject);
      req.write(Buffer.alloc(250, 0x44));
      setTimeout(() => {
        if (!req.destroyed) {
          req.write(Buffer.alloc(350, 0x55));
          req.end();
        }
      }, 15);
    });
    assert.equal(chunkedResult.status, 413);
    const chunkedJson = JSON.parse(chunkedResult.body) as { error?: string };
    assert.ok(typeof chunkedJson.error === 'string' && chunkedJson.error.length > 0);
    assert.equal(testStore.getInFlightReservedBytes(), 0);
    assert.equal(fs.existsSync(okUploadJson.attachment.fullPath), true, 'committed file must remain after rejected chunked upload');

    // 5. P1-04: Raw file downloads (normal, Range, HEAD, 416, and single-open handle identity)
    const fullRes = await fetch(`${s1.baseUrl}/api/workspace/file/raw?path=sample.txt`, {
      headers: { Authorization: `Bearer ${filesOnlyCred.token}` },
    });
    assert.equal(fullRes.status, 200);
    assert.equal(await fullRes.text(), '0123456789abcdef');

    const rangeRes = await fetch(`${s1.baseUrl}/api/workspace/file/raw?path=sample.txt`, {
      headers: { Authorization: `Bearer ${filesOnlyCred.token}`, Range: 'bytes=2-5' },
    });
    assert.equal(rangeRes.status, 206);
    assert.equal(await rangeRes.text(), '2345');

    const headRes = await fetch(`${s1.baseUrl}/api/workspace/file/raw?path=sample.txt`, {
      method: 'HEAD',
      headers: { Authorization: `Bearer ${filesOnlyCred.token}` },
    });
    assert.equal(headRes.status, 200);
    assert.equal(headRes.headers.get('content-length'), '16');

    const invalidRangeRes = await fetch(`${s1.baseUrl}/api/workspace/file/raw?path=sample.txt`, {
      headers: { Authorization: `Bearer ${filesOnlyCred.token}`, Range: 'bytes=999-1000' },
    });
    assert.equal(invalidRangeRes.status, 416);

    // Direct test of openWorkspaceFileForStreaming handle reuse & path swap resilience:
    // Verify symlink swap after inspection (when OS allows symlinks) and single-handle read/close.
    const targetA = path.join(wsDir, 'target-a.txt');
    const targetB = path.join(wsDir, 'target-b.txt');
    const linkFile = path.join(wsDir, 'swap-link.txt');
    fs.writeFileSync(targetA, 'ORIGINAL-BYTES-1234', 'utf8');
    fs.writeFileSync(targetB, 'SWAPPED-EVIL-BYTES!', 'utf8');
    let pathToOpen = 'target-a.txt';
    let symlinkCreated = false;
    try {
      fs.symlinkSync(targetA, linkFile, 'file');
      pathToOpen = 'swap-link.txt';
      symlinkCreated = true;
    } catch {
      // Windows without Developer Mode may forbid file symlinks
    }
    const opened = await openWorkspaceFileForStreaming(wsDir, pathToOpen);
    let closeCount = 0;
    const origClose = opened.handle.close.bind(opened.handle);
    opened.handle.close = async () => {
      closeCount += 1;
      return origClose();
    };
    try {
      if (symlinkCreated) {
        fs.unlinkSync(linkFile);
        fs.symlinkSync(targetB, linkFile, 'file');
      }
      const chunks: Buffer[] = [];
      await new Promise<void>((resolve, reject) => {
        const stream = opened.handle.createReadStream({ start: 0, end: 18, autoClose: false });
        stream.on('data', (c) => chunks.push(c as Buffer));
        stream.once('end', () => resolve());
        stream.once('error', reject);
      });
      assert.equal(Buffer.concat(chunks).toString('utf8'), 'ORIGINAL-BYTES-1234');
    } finally {
      await opened.handle.close();
      assert.ok(closeCount >= 1);
    }

    // Disconnect cleanup on /api/workspace/file/raw: mid-stream abort AND early disconnect during open both close handle cleanly
    const bigFile = path.join(wsDir, 'big-stream.bin');
    fs.writeFileSync(bigFile, Buffer.alloc(512 * 1024, 0x41));
    const midStreamHandleIdx = openedHandleCloseCounts.length;
    const dlController = new AbortController();
    const rawResp = await fetch(`${s1.baseUrl}/api/workspace/file/raw?path=big-stream.bin`, {
      headers: { Authorization: `Bearer ${filesOnlyCred.token}` },
      signal: dlController.signal,
    });
    assert.equal(rawResp.status, 200);
    const reader = rawResp.body!.getReader();
    await reader.read();
    dlController.abort();
    await reader.cancel().catch(() => {});
    await waitFor(() => (openedHandleCloseCounts[midStreamHandleIdx] ?? 0) >= 1);

    // Early disconnect while openFileForStreamingFn is still pending
    const earlyHandleIdx = openedHandleCloseCounts.length;
    let openStartedResolve!: () => void;
    const openStarted = new Promise<void>((r) => {
      openStartedResolve = r;
    });
    delayNextOpenResolve = openStartedResolve;
    const earlyController = new AbortController();
    const earlyFetch = fetch(`${s1.baseUrl}/api/workspace/file/raw?path=sample.txt`, {
      headers: { Authorization: `Bearer ${filesOnlyCred.token}` },
      signal: earlyController.signal,
    }).catch(() => null);
    setTimeout(() => earlyController.abort(), 10);
    await Promise.all([openStarted, earlyFetch]);
    await waitFor(() => (openedHandleCloseCounts[earlyHandleIdx] ?? 0) >= 1);

    wsNoChat.ws.close();
  } finally {
    await cloudflared.stop(false);
    for (const wss of [wss1, wss2]) {
      for (const client of wss.clients) {
        client.terminate();
      }
      wss.close();
    }
    await Promise.all([closeServer(s1.server), closeServer(s2.server)]);
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('Bridge Integration: authenticated machine reconnects without new 6-digit pairing code and blocks revoked or proxied peers', { timeout: 8000 }, async () => {
  const root = makeTempDir('agy-reconnect-');
  const auth = new AuthManager({ stateDir: path.join(root, 'auth'), legacyEnvToken: '' });
  const security = new SecurityPolicyManager({ stateDir: path.join(root, 'sec') });
  const runner = new AgyRunner();
  const cloudflared = new CloudflaredManager(18765, {}, { stateDir: path.join(root, 'cf') });

  let simulatedPeer: { tailscalePeerId?: string; tailscaleIps?: string[]; tailscaleHostName?: string } | null = null;
  const runtime = createBridgeRuntime({
    auth,
    security,
    runner,
    cloudflared,
    desktopHostToken: 'desktop-host-token-123456',
    resolveTailscalePeer: async (req) => {
      if (req.headers['cf-ray'] !== undefined || req.headers['x-forwarded-for'] !== undefined) {
        return null;
      }
      return simulatedPeer;
    },
  });

  const srv = await startHttpServer(runtime.app);
  try {
    // 1. Fresh unpaired machine over Tailscale cannot reconnect without 6-digit code
    simulatedPeer = { tailscalePeerId: 'peer-phone-a', tailscaleIps: ['100.64.0.15'], tailscaleHostName: 'phone-a' };
    const unauthRes = await fetch(`${srv.baseUrl}/api/pair/reconnect`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceName: 'Phone A', clientId: 'and-phone-a-001' }),
    });
    assert.equal(unauthRes.status, 401);
    const unauthJson = (await unauthRes.json()) as { ok: boolean; requiresPairingCode?: boolean };
    assert.equal(unauthJson.ok, false);
    assert.equal(unauthJson.requiresPairingCode, true);

    // 2. Pair once with 6-digit pairing code
    const code1 = auth.getActivePairingCode().code;
    const pairRes = await fetch(`${srv.baseUrl}/api/pair/exchange`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code: code1, deviceName: 'Phone A', clientId: 'and-phone-a-001' }),
    });
    assert.equal(pairRes.status, 200);
    const pairJson = (await pairRes.json()) as { ok: boolean; token: string; deviceId: string; machineId: string };
    assert.equal(pairJson.ok, true);
    assert.equal(pairJson.machineId, auth.getMachineId());
    assert.equal(auth.listDevices().length, 1);

    // Remember the rotated pairing code to confirm reconnect does NOT consume it
    const activeCodeAfterPair = auth.getActivePairingCode().code;

    // 3. Token-based reconnect (e.g. rotated Cloudflared Quick Tunnel URL) succeeds WITHOUT pairing code
    const tokenReconnRes = await fetch(`${srv.baseUrl}/api/pair/reconnect`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${pairJson.token}`,
        'cf-ray': 'fake-cf-edge-123',
      },
      body: JSON.stringify({ deviceName: 'Phone A', clientId: 'and-phone-a-001' }),
    });
    assert.equal(tokenReconnRes.status, 200);
    const tokenReconnJson = (await tokenReconnRes.json()) as {
      ok: boolean;
      reused: boolean;
      reissued: boolean;
      token: string;
      deviceId: string;
      machineId: string;
    };
    assert.equal(tokenReconnJson.ok, true);
    assert.equal(tokenReconnJson.reused, true);
    assert.equal(tokenReconnJson.reissued, false);
    assert.equal(tokenReconnJson.token, pairJson.token);
    assert.equal(tokenReconnJson.deviceId, pairJson.deviceId);
    assert.equal(tokenReconnJson.machineId, auth.getMachineId());
    assert.equal(auth.getActivePairingCode().code, activeCodeAfterPair);

    // 4. Proxied (Cloudflared) request WITHOUT token is strictly rejected even if same machine
    const proxiedNoToken = await fetch(`${srv.baseUrl}/api/pair/reconnect`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'cf-ray': 'fake-cf-edge-456' },
      body: JSON.stringify({ deviceName: 'Phone A', clientId: 'and-phone-a-001' }),
    });
    assert.equal(proxiedNoToken.status, 401);

    // 5. Direct Tailscale reconnect WITHOUT token (e.g. app reinstall) succeeds in-place without 6-digit code
    const peerReconnRes = await fetch(`${srv.baseUrl}/api/pair/reconnect`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceName: 'Phone A Reinstalled', clientId: 'and-phone-a-002' }),
    });
    assert.equal(peerReconnRes.status, 200);
    const peerReconnJson = (await peerReconnRes.json()) as {
      ok: boolean;
      reused: boolean;
      reissued: boolean;
      token: string;
      deviceId: string;
    };
    assert.equal(peerReconnJson.ok, true);
    assert.equal(peerReconnJson.reused, true);
    assert.equal(peerReconnJson.reissued, true);
    assert.equal(peerReconnJson.deviceId, pairJson.deviceId);
    assert.notEqual(peerReconnJson.token, pairJson.token);
    assert.equal(auth.listDevices().length, 1);
    assert.equal(auth.getActivePairingCode().code, activeCodeAfterPair);

    // Verify reissued token works on /api/ping and exposes machineId + deviceId
    const pingRes = await fetch(`${srv.baseUrl}/api/ping`, {
      headers: { Authorization: `Bearer ${peerReconnJson.token}` },
    });
    assert.equal(pingRes.status, 200);
    const pingJson = (await pingRes.json()) as { ok: boolean; machineId: string; deviceId: string };
    assert.equal(pingJson.ok, true);
    assert.equal(pingJson.machineId, auth.getMachineId());
    assert.equal(pingJson.deviceId, pairJson.deviceId);

    // 6. Different Tailscale peer without token is rejected
    simulatedPeer = { tailscalePeerId: 'peer-phone-b', tailscaleIps: ['100.64.0.99'], tailscaleHostName: 'phone-b' };
    const otherPeerRes = await fetch(`${srv.baseUrl}/api/pair/reconnect`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceName: 'Phone B', clientId: 'and-phone-b-001' }),
    });
    assert.equal(otherPeerRes.status, 401);

    // 7. After revoking Phone A, BOTH token and trusted Tailscale peer reconnect are blocked
    const revokeRes = await fetch(`${srv.baseUrl}/pair/api/devices/${pairJson.deviceId}/revoke`, {
      method: 'POST',
      headers: {
        Host: new URL(srv.baseUrl).host,
        'X-Bridge-Desktop-Token': 'desktop-host-token-123456',
      },
    });
    assert.equal(revokeRes.status, 200);

    simulatedPeer = { tailscalePeerId: 'peer-phone-a', tailscaleIps: ['100.64.0.15'], tailscaleHostName: 'phone-a' };
    const revokedPeerRes = await fetch(`${srv.baseUrl}/api/pair/reconnect`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceName: 'Phone A', clientId: 'and-phone-a-002' }),
    });
    assert.equal(revokedPeerRes.status, 401);

    const revokedTokenRes = await fetch(`${srv.baseUrl}/api/pair/reconnect`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${peerReconnJson.token}`,
      },
      body: JSON.stringify({ deviceName: 'Phone A', clientId: 'and-phone-a-002' }),
    });
    assert.equal(revokedTokenRes.status, 401);
  } finally {
    await cloudflared.stop(false);
    await closeServer(srv.server);
    fs.rmSync(root, { recursive: true, force: true });
  }
});
