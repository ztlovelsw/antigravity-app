import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { Readable } from 'node:stream';
import test from 'node:test';
import { AuthManager } from '../src/auth.js';
import { readArtifact } from '../src/conversations.js';
import { validatePromptRequest } from '../src/schemas.js';
import { SecurityPolicyManager } from '../src/security.js';
import { AttachmentStore, resolveSafePath } from '../src/workspace.js';

function makeTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test('AuthManager: non-ASCII 6-char pairing codes never throw and one-time consume rotates code', () => {
  const dir = makeTempDir('agy-auth-test-');
  try {
    const auth = new AuthManager({ stateDir: dir, legacyEnvToken: '' });
    const first = auth.getActivePairingCode();
    assert.match(first.code, /^\d{6}$/);

    // 6 multi-byte UTF-8 characters (6 JS chars, 18 UTF-8 bytes) must return false cleanly
    assert.equal(auth.verifyPairingCode('一二三四五六'), false);
    assert.equal(auth.verifyPairingCode('12345a'), false);
    assert.equal(auth.verifyPairingCode(''), false);

    // Valid code succeeds once and rotates immediately
    assert.equal(auth.consumePairingCode(first.code), true);
    assert.equal(auth.verifyPairingCode(first.code), false);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('AuthManager: per-device tokens support individual revocation and bounded rate limit table', () => {
  const dir = makeTempDir('agy-dev-test-');
  try {
    const auth = new AuthManager({ stateDir: dir, legacyEnvToken: '' });
    const devA = auth.issueDeviceToken('Phone A');
    const devB = auth.issueDeviceToken('Phone B');

    assert.equal(auth.authenticateToken(devA.token)?.deviceId, devA.deviceId);
    assert.equal(auth.authenticateToken(devB.token)?.deviceId, devB.deviceId);

    assert.equal(auth.revokeDevice(devA.deviceId), true);
    assert.equal(auth.authenticateToken(devA.token), null);
    assert.equal(auth.authenticateToken(devB.token)?.deviceId, devB.deviceId);

    // Rate limit map stays bounded under rotating client keys
    for (let i = 0; i < 1200; i += 1) {
      auth.recordPairingFailure(`ip-${i}`);
    }
    assert.ok(auth.getRateLimitEntryCount() <= 1024);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('AuthManager: stable machineId, peer binding, and passwordless trusted peer reissue respect revocation', () => {
  const dir = makeTempDir('agy-trusted-peer-');
  try {
    const auth1 = new AuthManager({ stateDir: dir, legacyEnvToken: '' });
    const machineId = auth1.getMachineId();
    assert.match(machineId, /^brg-[0-9a-f]{16}$/);

    // Unknown peer cannot reconnect without pairing code
    assert.equal(
      auth1.reissueTrustedPeerToken({
        peer: { tailscalePeerId: 'peer-phone-1', tailscaleIps: ['100.64.0.9'], tailscaleHostName: 'phone-1' },
      }),
      null
    );

    // Pair initially over Cloudflared (no Tailscale peer yet), then bind Tailscale peer on later request
    const paired = auth1.issueDeviceToken('Pixel 9', ['chat', 'files', 'config', 'terminal'], {
      clientId: 'and-client-001',
    });
    assert.equal(
      auth1.recordDeviceIdentity(paired.deviceId, {
        peer: { tailscalePeerId: 'peer-phone-1', tailscaleIps: ['100.64.0.9'], tailscaleHostName: 'pixel-9' },
      }),
      true
    );

    // Restart AuthManager: machineId and peer binding persist across restarts
    const auth2 = new AuthManager({ stateDir: dir, legacyEnvToken: '' });
    assert.equal(auth2.getMachineId(), machineId);
    assert.equal(auth2.listDevices().length, 1);
    assert.equal(auth2.listDevices()[0]?.tailscaleIp, '100.64.0.9');

    // Trusted peer reconnect reissues fresh token in-place without duplicating device records
    const reissued = auth2.reissueTrustedPeerToken({
      peer: { tailscalePeerId: 'peer-phone-1', tailscaleIps: ['100.64.0.9'], tailscaleHostName: 'pixel-9' },
      clientId: 'and-client-002',
      deviceName: 'Pixel 9 Reinstalled',
    });
    assert.ok(reissued);
    assert.equal(reissued.deviceId, paired.deviceId);
    assert.notEqual(reissued.token, paired.token);
    assert.equal(auth2.listDevices().length, 1);
    assert.equal(auth2.authenticateToken(reissued.token)?.deviceId, paired.deviceId);

    // Different peer ID claiming the same IP must NOT match
    assert.equal(
      auth2.reissueTrustedPeerToken({
        peer: { tailscalePeerId: 'peer-attacker-2', tailscaleIps: ['100.64.0.9'], tailscaleHostName: 'evil' },
      }),
      null
    );

    // Revoking device blocks BOTH token auth AND trusted peer passwordless reconnect
    assert.equal(auth2.revokeDevice(paired.deviceId), true);
    assert.equal(auth2.authenticateToken(reissued.token), null);
    assert.equal(
      auth2.reissueTrustedPeerToken({
        peer: { tailscalePeerId: 'peer-phone-1', tailscaleIps: ['100.64.0.9'], tailscaleHostName: 'pixel-9' },
      }),
      null
    );
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('SecurityPolicyManager: defaults disable terminal and skipPermissions', () => {
  const dir = makeTempDir('agy-sec-test-');
  const prevTerm = process.env.AGY_ALLOW_TERMINAL;
  const prevSkip = process.env.AGY_ALLOW_SKIP_PERMISSIONS;
  delete process.env.AGY_ALLOW_TERMINAL;
  delete process.env.AGY_ALLOW_SKIP_PERMISSIONS;
  try {
    const sec = new SecurityPolicyManager({ stateDir: dir });
    const policy = sec.getPolicy();
    assert.equal(policy.allowTerminal, false);
    assert.equal(policy.allowSkipPermissions, false);

    const updated = sec.updatePolicy({ allowTerminal: true });
    assert.equal(updated.allowTerminal, true);
    assert.equal(updated.allowSkipPermissions, false);
  } finally {
    if (prevTerm !== undefined) process.env.AGY_ALLOW_TERMINAL = prevTerm;
    if (prevSkip !== undefined) process.env.AGY_ALLOW_SKIP_PERMISSIONS = prevSkip;
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('resolveSafePath & readArtifact: block traversal and symlink/junction escapes', () => {
  const root = makeTempDir('agy-ws-test-');
  try {
    const ws = path.join(root, 'workspace');
    const outside = path.join(root, 'outside');
    fs.mkdirSync(ws, { recursive: true });
    fs.mkdirSync(outside, { recursive: true });
    fs.writeFileSync(path.join(ws, 'ok.txt'), 'hello', 'utf8');
    fs.writeFileSync(path.join(outside, 'secret.txt'), 'top-secret', 'utf8');

    assert.equal(path.basename(resolveSafePath(ws, 'ok.txt')), 'ok.txt');
    assert.throws(() => resolveSafePath(ws, '../outside/secret.txt'), /traversal/i);

    // Create a symlink / junction pointing outside workspace
    const linkDir = path.join(ws, 'escape-link');
    try {
      fs.symlinkSync(outside, linkDir, process.platform === 'win32' ? 'junction' : 'dir');
      assert.throws(() => resolveSafePath(ws, 'escape-link/secret.txt'), /traversal/i);
    } catch (err: unknown) {
      // Skip only if OS forbids creating links without privileges
      const code = (err as { code?: string }).code;
      if (code !== 'EPERM' && code !== 'EACCES') throw err;
    }

    // Artifact boundary check
    const brain = path.join(root, 'brain');
    const convDir = path.join(brain, 'conv_123');
    fs.mkdirSync(convDir, { recursive: true });
    fs.writeFileSync(path.join(convDir, 'note.md'), '# hello', 'utf8');
    const okArt = readArtifact('conv_123', 'note.md', brain);
    assert.equal(okArt?.content, '# hello');
    assert.equal(readArtifact('conv_123', '../../outside/secret.txt', brain), null);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('AttachmentStore: binds attachments to device + workspace and enforces stream size limit', async () => {
  const dir = makeTempDir('agy-att-test-');
  try {
    const store = new AttachmentStore({
      rootDir: dir,
      maxFileBytes: 1024,
      maxTotalBytes: 4096,
      ttlMs: 60_000,
    });

    const saved = await store.saveStream({
      deviceId: 'dev-1',
      workspaceId: 'ws-a',
      fileName: '../evil/hello.txt',
      mimeType: 'text/plain',
      stream: Readable.from([Buffer.from('hello world')]),
    });

    assert.equal(saved.name, 'hello.txt');
    assert.equal(saved.size, 11);

    // Same device + same workspace resolves
    const resolved = store.resolveForRun({
      deviceId: 'dev-1',
      workspaceId: 'ws-a',
      attachmentIds: [saved.id],
    });
    assert.equal(resolved.length, 1);

    // Different device or workspace is rejected
    assert.throws(
      () => store.resolveForRun({ deviceId: 'dev-2', workspaceId: 'ws-a', attachmentIds: [saved.id] }),
      /无权访问/
    );
    assert.throws(
      () => store.resolveForRun({ deviceId: 'dev-1', workspaceId: 'ws-b', attachmentIds: [saved.id] }),
      /不匹配/
    );

    // Oversized stream is rejected and cleaned up
    await assert.rejects(
      () =>
        store.saveStream({
          deviceId: 'dev-1',
          workspaceId: 'ws-a',
          fileName: 'big.bin',
          stream: Readable.from([Buffer.alloc(2048, 65)]),
        }),
      /不能超过/
    );
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('validatePromptRequest: enforces shared runtime schema', () => {
  assert.equal(validatePromptRequest({}).ok, false);
  assert.equal(validatePromptRequest({ prompt: 'hi', mode: 'invalid-mode' }).ok, false);
  assert.equal(validatePromptRequest({ prompt: 'hi', effort: 'ultra' }).ok, false);
  assert.equal(validatePromptRequest({ prompt: 'hi', runId: 'bad id with spaces' }).ok, false);

  const valid = validatePromptRequest({
    runId: 'run-123_abc',
    prompt: 'hello',
    mode: 'auto',
    effort: 'high',
    attachments: [{ id: 'att-1234', name: 'a.png', isImage: true }],
  });
  assert.equal(valid.ok, true);
  if (valid.ok) {
    assert.equal(valid.value.attachments[0]?.id, 'att-1234');
    assert.equal(valid.value.mode, 'auto');
  }
});
