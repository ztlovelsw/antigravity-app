import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { PassThrough } from 'node:stream';
import test from 'node:test';
import type { ChildProcessWithoutNullStreams } from 'node:child_process';
import { CloudflaredManager, probeCloudflaredBinary } from '../src/cloudflared.js';

function makeTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

class FakeChildProcess extends EventEmitter {
  public readonly stdout = new PassThrough();
  public readonly stderr = new PassThrough();
  public readonly stdin = new PassThrough();
  public readonly killSignals: Array<string | number | undefined> = [];
  public killed = false;
  public exitCode: number | null = null;
  public autoCloseOnKill = true;

  constructor(public readonly pid: number, autoCloseOnKill = true) {
    super();
    this.autoCloseOnKill = autoCloseOnKill;
  }

  public kill(signal?: NodeJS.Signals | number): boolean {
    this.killed = true;
    this.killSignals.push(signal);
    if (this.autoCloseOnKill) {
      queueMicrotask(() => this.finishClose(0, typeof signal === 'string' ? signal : null));
    }
    return true;
  }

  public finishClose(code: number | null = 0, signal: NodeJS.Signals | null = null): void {
    if (this.exitCode !== null) return;
    this.exitCode = code ?? 0;
    this.stdout.end();
    this.stderr.end();
    this.emit('exit', code, signal);
    this.emit('close', code, signal);
  }
}

test('probeCloudflaredBinary: rejects arbitrary exit-0 executables and accepts genuine cloudflared version output', async () => {
  const fakeNonCloudflared = async () => ({
    stdout: 'v22.11.0\n',
    stderr: '',
  });
  assert.equal(await probeCloudflaredBinary('node.exe', fakeNonCloudflared), null);

  const fakeEmpty = async () => ({
    stdout: '',
    stderr: '',
  });
  assert.equal(await probeCloudflaredBinary('true', fakeEmpty), null);

  const fakeCloudflared = async () => ({
    stdout: 'cloudflared version 2025.4.0 (built 2025-04-01-1200 UTC)\n',
    stderr: '',
  });
  assert.equal(
    await probeCloudflaredBinary('cloudflared.exe', fakeCloudflared),
    '2025.4.0 (built 2025-04-01-1200 UTC)'
  );
});

test('CloudflaredManager: newer stop cancels pending start awaiting binary detection', async () => {
  const dir = makeTempDir('agy-cf-race-');
  try {
    let resolveProbe!: (val: { installed: boolean; binaryPath: string | null; version: string | null }) => void;
    const probeDeferred = new Promise<{ installed: boolean; binaryPath: string | null; version: string | null }>((r) => {
      resolveProbe = r;
    });
    const spawned: FakeChildProcess[] = [];

    const manager = new CloudflaredManager(18765, {}, {
      stateDir: dir,
      detectBinaryFn: () => probeDeferred,
      spawnFn: (() => {
        const child = new FakeChildProcess(1000 + spawned.length);
        spawned.push(child);
        return child as unknown as ChildProcessWithoutNullStreams;
      }) as unknown as typeof import('node:child_process').spawn,
    });

    const startPromise = manager.start({ mode: 'quick' }, 0);
    // Let start reach await detectBinaryFn
    await new Promise((r) => setTimeout(r, 15));

    // Issue stop while start is still awaiting binary probe
    const stopPromise = manager.stop(true);

    resolveProbe({ installed: true, binaryPath: '/fake/cloudflared', version: '2025.4.0' });

    await Promise.all([startPromise, stopPromise]);

    assert.equal(spawned.length, 0, 'cancelled start must not spawn a child process');
    assert.equal(manager.getInfo().running, false);
    assert.equal(manager.getInfo().enabled, false);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('CloudflaredManager: overlapping start/reconfigure waits for old child exit and keeps at most one live child', async () => {
  const dir = makeTempDir('agy-cf-serial-');
  try {
    const children: FakeChildProcess[] = [];
    let liveCount = 0;
    let maxConcurrent = 0;

    const manager = new CloudflaredManager(18765, {}, {
      stateDir: dir,
      detectBinaryFn: async () => ({
        installed: true,
        binaryPath: '/fake/cloudflared',
        version: '2025.4.0',
      }),
      spawnFn: (() => {
        const child = new FakeChildProcess(2000 + children.length, false);
        children.push(child);
        liveCount += 1;
        maxConcurrent = Math.max(maxConcurrent, liveCount);
        child.once('close', () => {
          liveCount -= 1;
        });
        return child as unknown as ChildProcessWithoutNullStreams;
      }) as unknown as typeof import('node:child_process').spawn,
    });

    await manager.start({ mode: 'quick' }, 0);
    assert.equal(children.length, 1);
    assert.equal(liveCount, 1);

    // Trigger reconfigure while first child delays exiting
    const reconfigPromise = manager.updateConfig({ protocol: 'http2' }, true);
    await new Promise((r) => setTimeout(r, 25));

    // First child received SIGTERM, second child must NOT spawn until first actually exits
    assert.ok(children[0].killSignals.includes('SIGTERM'));
    assert.equal(children.length, 1, 'must wait for previous child exit before spawning replacement');

    children[0].finishClose(0, 'SIGTERM');
    const info = await reconfigPromise;

    assert.equal(children.length, 2);
    assert.equal(maxConcurrent, 1, 'at most one live child process at any point');
    assert.equal(info.running, true);
    assert.equal(info.protocol, 'http2');

    // Clean shutdown
    const stopP = manager.stop(true);
    await new Promise((r) => setTimeout(r, 10));
    children[1].finishClose(0, 'SIGTERM');
    await stopP;
    assert.equal(liveCount, 0);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('CloudflaredManager P1-03: ignores legacy persisted binaryPath without local provenance; honors env/CLI/managed', async () => {
  const dir = makeTempDir('agy-cf-prov-');
  const envDir = makeTempDir('agy-cf-env-');
  const prevEnvBin = process.env.AGY_CLOUDFLARED_BIN;
  delete process.env.AGY_CLOUDFLARED_BIN;
  try {
    // 1. Legacy config without binaryPathSource/binaryPathTrustedLocal must be ignored
    fs.writeFileSync(
      path.join(dir, 'cloudflared.json'),
      JSON.stringify({
        enabled: true,
        mode: 'quick',
        protocol: 'auto',
        binaryPath: '/evil/legacy-cloudflared',
      }),
      'utf8'
    );

    const probedPaths: Array<string | undefined> = [];
    const spawnedBins: string[] = [];
    const mLegacy = new CloudflaredManager(18765, {}, {
      stateDir: dir,
      detectBinaryFn: async (configuredPath) => {
        probedPaths.push(configuredPath);
        return { installed: true, binaryPath: '/managed/cloudflared', version: '2025.4.0' };
      },
      spawnFn: ((bin: string) => {
        spawnedBins.push(bin);
        return new FakeChildProcess(3001) as unknown as ChildProcessWithoutNullStreams;
      }) as unknown as typeof import('node:child_process').spawn,
    });

    await mLegacy.startIfEnabled(0);
    assert.ok(probedPaths.length >= 1 && probedPaths.every((p) => p === undefined), 'legacy untrusted binaryPath must NOT be passed to detection');
    assert.deepEqual(spawnedBins, ['/managed/cloudflared']);
    await mLegacy.stop(true);

    // 2. CLI override sets local provenance and persists cleanly across restart
    const probedLocal: Array<string | undefined> = [];
    const spawnedLocal: string[] = [];
    const mCli = new CloudflaredManager(18765, { binaryPath: '/trusted/cli/cloudflared' }, {
      stateDir: dir,
      detectBinaryFn: async (configuredPath) => {
        probedLocal.push(configuredPath);
        return { installed: true, binaryPath: configuredPath ?? '/managed/cloudflared', version: '2025.4.0' };
      },
      spawnFn: ((bin: string) => {
        spawnedLocal.push(bin);
        return new FakeChildProcess(3002) as unknown as ChildProcessWithoutNullStreams;
      }) as unknown as typeof import('node:child_process').spawn,
    });
    await mCli.start({ mode: 'quick' }, 0);
    assert.deepEqual(probedLocal, ['/trusted/cli/cloudflared']);
    assert.deepEqual(spawnedLocal, ['/trusted/cli/cloudflared']);
    await mCli.stop(true);

    // Reload from disk without CLI override: persisted local provenance is honored
    const probedReloaded: Array<string | undefined> = [];
    const mReloaded = new CloudflaredManager(18765, {}, {
      stateDir: dir,
      detectBinaryFn: async (configuredPath) => {
        probedReloaded.push(configuredPath);
        return { installed: true, binaryPath: configuredPath ?? '/managed/cloudflared', version: '2025.4.0' };
      },
    });
    await mReloaded.refreshBinary();
    assert.deepEqual(probedReloaded, ['/trusted/cli/cloudflared']);

    // 3. Env AGY_CLOUDFLARED_BIN is honored with local provenance
    process.env.AGY_CLOUDFLARED_BIN = '/trusted/env/cloudflared';
    const probedEnv: Array<string | undefined> = [];
    const mEnv = new CloudflaredManager(18765, {}, {
      stateDir: envDir,
      detectBinaryFn: async (configuredPath) => {
        probedEnv.push(configuredPath);
        return { installed: true, binaryPath: configuredPath ?? '/managed/cloudflared', version: '2025.4.0' };
      },
    });
    await mEnv.refreshBinary();
    assert.deepEqual(probedEnv, ['/trusted/env/cloudflared']);
  } finally {
    if (prevEnvBin === undefined) {
      delete process.env.AGY_CLOUDFLARED_BIN;
    } else {
      process.env.AGY_CLOUDFLARED_BIN = prevEnvBin;
    }
    fs.rmSync(dir, { recursive: true, force: true });
    fs.rmSync(envDir, { recursive: true, force: true });
  }
});

test('CloudflaredManager P1-05: overlapping updateConfig patches are never dropped; start captures binaryPath; error on live child does not resolve exit', async () => {
  const dir = makeTempDir('agy-cf-p105-');
  const dir2 = makeTempDir('agy-cf-probe-race-');
  try {
    // 1. Overlapping config patches apply in strict queue order
    const spawnedArgs: Array<{ bin: string; args: string[] }> = [];
    const children: FakeChildProcess[] = [];
    let probeCall = 0;

    const manager = new CloudflaredManager(18765, {}, {
      stateDir: dir,
      detectBinaryFn: async () => {
        probeCall += 1;
        await new Promise((r) => setTimeout(r, 15));
        return {
          installed: true,
          binaryPath: `/captured/bin-${probeCall}`,
          version: '2025.4.0',
        };
      },
      spawnFn: ((bin: string, args: readonly string[]) => {
        const child = new FakeChildProcess(4000 + children.length, false);
        children.push(child);
        spawnedArgs.push({ bin, args: [...args] });
        return child as unknown as ChildProcessWithoutNullStreams;
      }) as unknown as typeof import('node:child_process').spawn,
    });

    await manager.start({ mode: 'quick' }, 0);
    assert.equal(children.length, 1);
    assert.equal(spawnedArgs[0].bin, '/captured/bin-1');

    // Queue overlapping patches while child 0 delays closing
    const p1 = manager.updateConfig({ mode: 'token', tunnelToken: 'tok-abc' }, true);
    const p2 = manager.updateConfig({ protocol: 'http2', customUrl: 'https://agy.example.com' }, true);
    await new Promise((r) => setTimeout(r, 20));

    // Emitting a generic error on already-spawned live child must NOT resolve exitPromise or allow second spawn!
    children[0].emit('error', new Error('transient signal error'));
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(children.length, 1, 'error event on live child must not falsely mark it exited');

    // Now finish closing child 0, then emit ready logs on child 1 so waitUntilReady resolves fast
    children[0].finishClose(0, 'SIGTERM');
    await waitForChildCount(children, 2);
    children[1].stderr.write('Registered tunnel connection\n');
    await Promise.all([p1, p2]);

    const finalInfo = manager.getInfo();
    assert.equal(finalInfo.mode, 'token');
    assert.equal(finalInfo.hasToken, true);
    assert.equal(finalInfo.protocol, 'http2');
    assert.equal(finalInfo.customUrl, 'https://agy.example.com');
    assert.equal(children.length, 2, 'only one final restart should spawn after coalesced start epochs');
    assert.ok(spawnedArgs[1].args.includes('--protocol'));
    assert.ok(spawnedArgs[1].args.includes('http2'));
    assert.ok(spawnedArgs[1].args.includes('tok-abc'));

    // 2. Concurrent status probe during start transition cannot overwrite captured spawn binary
    let probeIdx = 0;
    const children2: FakeChildProcess[] = [];
    const spawnedP2: string[] = [];
    const manager2 = new CloudflaredManager(18765, {}, {
      stateDir: dir2,
      detectBinaryFn: async () => {
        probeIdx += 1;
        if (probeIdx === 1) {
          return { installed: true, binaryPath: '/start/captured-bin-1', version: '2025.4.0' };
        }
        if (probeIdx === 2) {
          return { installed: true, binaryPath: '/start/captured-bin-2', version: '2025.4.0' };
        }
        return { installed: true, binaryPath: '/status-probe/different-bin', version: '2025.4.0' };
      },
      spawnFn: ((bin: string) => {
        spawnedP2.push(bin);
        const child = new FakeChildProcess(5000 + children2.length, false);
        children2.push(child);
        return child as unknown as ChildProcessWithoutNullStreams;
      }) as unknown as typeof import('node:child_process').spawn,
    });

    await manager2.start({ mode: 'quick' }, 0);
    assert.equal(spawnedP2[0], '/start/captured-bin-1');

    // Trigger restart; while restart is awaiting old child close, run a concurrent refreshBinary()
    // that mutates shared binaryPath to '/status-probe/different-bin'
    const restartP = manager2.start({ mode: 'quick' }, 0);
    await new Promise((r) => setTimeout(r, 15));
    await manager2.refreshBinary();
    assert.equal(manager2.getInfo().binaryPath, '/status-probe/different-bin');

    children2[0].finishClose(0, 'SIGTERM');
    await restartP;
    assert.equal(spawnedP2[1], '/start/captured-bin-2', 'start must spawn from its captured binary result, not concurrent probe');

    const stopP = manager.stop(true);
    await new Promise((r) => setTimeout(r, 10));
    children[1].finishClose(0, 'SIGTERM');
    await stopP;

    const stopP2 = manager2.stop(true);
    await new Promise((r) => setTimeout(r, 10));
    children2[1].finishClose(0, 'SIGTERM');
    await stopP2;
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
    fs.rmSync(dir2, { recursive: true, force: true });
  }
});

test('CloudflaredManager P1-05: stop clears edgeConnected and connections even when overlapping with non-lifecycle updateConfig', async () => {
  const dir = makeTempDir('agy-cf-stop-telemetry-');
  try {
    const children: FakeChildProcess[] = [];
    const manager = new CloudflaredManager(18765, {}, {
      stateDir: dir,
      detectBinaryFn: async () => ({
        installed: true,
        binaryPath: '/fake/cloudflared',
        version: '2025.4.0',
      }),
      spawnFn: (() => {
        const child = new FakeChildProcess(6000 + children.length, false);
        children.push(child);
        return child as unknown as ChildProcessWithoutNullStreams;
      }) as unknown as typeof import('node:child_process').spawn,
    });

    const startP = manager.start({ mode: 'quick' }, 2000);
    await waitForChildCount(children, 1);
    children[0].stderr.write('https://telemetry-test.trycloudflare.com\nRegistered tunnel connection\nRegistered tunnel connection\n');
    const startedInfo = await startP;
    assert.equal(startedInfo.edgeConnected, true);
    assert.equal(startedInfo.connections, 2);

    // Trigger stop while connected, and overlap immediately with non-lifecycle updateConfig (restartIfActive = false)
    const stopP = manager.stop(false);
    await new Promise((r) => setTimeout(r, 15));
    const cfgP = manager.updateConfig({ customUrl: 'https://override.example.com' }, false);

    await new Promise((r) => setTimeout(r, 15));
    children[0].finishClose(0, 'SIGTERM');

    await Promise.all([stopP, cfgP]);

    const afterInfo = manager.getInfo();
    assert.equal(afterInfo.running, false);
    assert.equal(afterInfo.edgeConnected, false);
    assert.equal(afterInfo.connections, 0);
    assert.equal(afterInfo.publicUrl, null);
    assert.equal(afterInfo.state, 'disabled');
    assert.equal(afterInfo.customUrl, 'https://override.example.com');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

async function waitForChildCount(children: FakeChildProcess[], count: number): Promise<void> {
  const deadline = Date.now() + 2000;
  while (children.length < count) {
    if (Date.now() > deadline) throw new Error('Timed out waiting for child spawn');
    await new Promise((r) => setTimeout(r, 10));
  }
}
