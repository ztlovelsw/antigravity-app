import { spawn, type ChildProcessByStdio } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { EventEmitter } from 'node:events';
import type { Readable } from 'node:stream';
import { getConversationRunState } from './conversations.js';

export interface PromptAttachmentRef {
  name: string;
  fullPath: string;
  mimeType?: string;
  isImage?: boolean;
}

export interface RunPromptOptions {
  runId?: string;
  prompt: string;
  conversationId?: string;
  workspace?: string;
  model?: string;
  mode?: 'accept-edits' | 'auto' | 'plan';
  effort?: 'low' | 'medium' | 'high' | 'xhigh' | 'max';
  sandbox?: boolean;
  addDirs?: string[];
  skipPermissions?: boolean;
  attachments?: PromptAttachmentRef[];
}

export interface ActiveRunSummary {
  runId: string;
  conversationId?: string;
  workspace: string;
  startedAt: string;
  title: string;
  model?: string;
  phase: string;
  lastTool?: string;
  accumulatedText?: string;
  accumulatedThought?: string;
}

export interface StreamEvent {
  type:
    | 'run_started'
    | 'init'
    | 'text_delta'
    | 'thought_delta'
    | 'tool_step'
    | 'step_done'
    | 'result'
    | 'error'
    | 'aborted';
  runId: string;
  conversationId?: string;
  stepIndex?: number;
  stepType?: string;
  state?: string;
  text?: string;
  thought?: string;
  toolName?: string;
  toolArgs?: string;
  model?: string;
  cwd?: string;
  durationSeconds?: number;
  usage?: {
    inputTokens: number;
    outputTokens: number;
    thinkingTokens: number;
    cacheReadTokens: number;
    totalTokens: number;
  };
  error?: string;
  timestamp: string;
  activeRuns?: ActiveRunSummary[];
}

interface ActiveRun {
  runId: string;
  proc: ChildProcessByStdio<null, Readable, Readable>;
  conversationId?: string;
  workspace: string;
  startedAt: string;
  lastActivityAtMs: number;
  title: string;
  model?: string;
  phase: 'starting' | 'thinking' | 'tool' | 'responding';
  lastTool?: string;
  accumulatedText: string;
  accumulatedThought: string;
  stdoutBuf: string;
  stderrBuf: string;
  terminalEmitted: boolean;
  finalized: boolean;
  postResultKillTimer?: NodeJS.Timeout;
  exitFallbackTimer?: NodeJS.Timeout;
}

const STALE_ACTIVITY_THRESHOLD_MS = 20_000;
const STALE_DB_IDLE_GRACE_MS = 5_000;
const POST_RESULT_EXIT_GRACE_MS = 5_000;
const EXIT_CLOSE_GRACE_MS = 400;
const WATCHDOG_INTERVAL_MS = 12_000;
const RECONCILE_THROTTLE_MS = 4_000;

export class AgyRunner extends EventEmitter {
  private activeRuns = new Map<string, ActiveRun>();
  private watchdogTimer: NodeJS.Timeout | null = null;
  private lastReconcileAtMs = 0;

  private ensureWatchdog(): void {
    if (this.watchdogTimer || this.activeRuns.size === 0) return;
    this.watchdogTimer = setInterval(() => {
      this.reconcileStaleRuns();
    }, WATCHDOG_INTERVAL_MS);
    this.watchdogTimer.unref();
  }

  private maybeStopWatchdog(): void {
    if (this.activeRuns.size === 0 && this.watchdogTimer) {
      clearInterval(this.watchdogTimer);
      this.watchdogTimer = null;
    }
  }

  private formatRunSummary(r: ActiveRun): ActiveRunSummary {
    return {
      runId: r.runId,
      conversationId: r.conversationId,
      workspace: r.workspace,
      startedAt: r.startedAt,
      title: r.title,
      model: r.model,
      phase: r.phase,
      lastTool: r.lastTool,
      accumulatedText: r.accumulatedText || undefined,
      accumulatedThought: r.accumulatedThought || undefined,
    };
  }

  public getActiveRuns(): ActiveRunSummary[] {
    const now = Date.now();
    if (this.activeRuns.size > 0 && now - this.lastReconcileAtMs >= RECONCILE_THROTTLE_MS) {
      this.reconcileStaleRuns();
    }
    return Array.from(this.activeRuns.values()).map((r) => this.formatRunSummary(r));
  }

  private getActiveRunSnapshot(): ActiveRunSummary[] {
    return Array.from(this.activeRuns.values()).map((r) => this.formatRunSummary(r));
  }

  /**
   * Detects runs whose agy CLI child hung (or was superseded by a desktop IDE continuation)
   * after the conversation itself already transitioned back to CASCADE_RUN_STATUS_IDLE.
   */
  public reconcileStaleRuns(): void {
    this.lastReconcileAtMs = Date.now();
    if (this.activeRuns.size === 0) {
      this.maybeStopWatchdog();
      return;
    }

    const now = Date.now();
    for (const active of Array.from(this.activeRuns.values())) {
      if (active.finalized || active.terminalEmitted) {
        this.activeRuns.delete(active.runId);
        continue;
      }
      if (!active.conversationId) continue;
      if (now - active.lastActivityAtMs < STALE_ACTIVITY_THRESHOLD_MS) continue;

      const dbState = getConversationRunState(active.conversationId);
      if (!dbState) continue;
      if (
        dbState.status === 'CASCADE_RUN_STATUS_IDLE' &&
        !dbState.notFullyIdle &&
        dbState.lastModifiedMs > active.lastActivityAtMs + STALE_DB_IDLE_GRACE_MS
      ) {
        active.terminalEmitted = true;
        active.finalized = true;
        this.clearRunTimers(active);
        this.activeRuns.delete(active.runId);
        this.terminateProcessTree(active.proc);
        this.emitEvent({
          type: 'result',
          runId: active.runId,
          conversationId: active.conversationId,
          text: active.accumulatedText || undefined,
          state: 'SUCCESS',
          timestamp: new Date().toISOString(),
          activeRuns: this.getActiveRunSnapshot(),
        });
      }
    }
    this.maybeStopWatchdog();
  }

  public startRun(options: RunPromptOptions): { runId: string } {
    const runId = options.runId || crypto.randomUUID();
    const cwd = options.workspace && fs.existsSync(options.workspace) ? options.workspace : process.cwd();

    const args: string[] = ['--output-format', 'stream-json'];

    if (options.conversationId && options.conversationId.trim()) {
      args.push('--resume', options.conversationId.trim());
    }
    if (options.model && options.model.trim()) {
      args.push('--model', options.model.trim());
    }
    if (options.mode) {
      args.push('--mode', options.mode);
    }
    if (options.effort) {
      args.push('--effort', options.effort);
    }
    if (options.sandbox) {
      args.push('--sandbox');
    }
    if (options.skipPermissions) {
      args.push('--dangerously-skip-permissions');
    }

    const extraDirs = new Set<string>();
    if (Array.isArray(options.addDirs)) {
      for (const d of options.addDirs) {
        if (d && fs.existsSync(d)) extraDirs.add(path.resolve(d));
      }
    }

    const validAttachments = Array.isArray(options.attachments)
      ? options.attachments.filter((a) => a && typeof a.fullPath === 'string' && fs.existsSync(a.fullPath))
      : [];

    for (const att of validAttachments) {
      const dir = path.dirname(path.resolve(att.fullPath));
      if (!dir.toLowerCase().startsWith(path.resolve(cwd).toLowerCase())) {
        extraDirs.add(dir);
      }
    }

    for (const d of extraDirs) {
      args.push('--add-dir', d);
    }

    let finalPrompt = options.prompt;
    if (validAttachments.length > 0) {
      const attLines = validAttachments.map((att) => {
        const kind = att.isImage ? '图片' : '文件';
        return `- [${kind}] ${att.name}: ${att.fullPath}`;
      });
      const attBlock =
        `用户从手机端上传了以下附件（请优先使用 read_file 读取并查看这些文件/图片内容再回答）：\n` +
        attLines.join('\n');
      finalPrompt = finalPrompt.trim() ? `${finalPrompt}\n\n${attBlock}` : attBlock;
    }

    // Attach prompt safely with --print=<prompt> so flags are never misparsed
    args.push(`--print=${finalPrompt}`);

    // Ignore stdin so child commands (e.g. ripgrep) never detect an open pipe and block on stdin EOF
    const proc = spawn('agy', args, {
      cwd,
      windowsHide: true,
      env: { ...process.env },
      stdio: ['ignore', 'pipe', 'pipe'],
    });

    const active: ActiveRun = {
      runId,
      proc,
      conversationId: options.conversationId,
      workspace: cwd,
      startedAt: new Date().toISOString(),
      lastActivityAtMs: Date.now(),
      title: options.prompt.trim().slice(0, 42) || (validAttachments[0]?.name ? `附件: ${validAttachments[0].name}` : '活跃任务'),
      model: options.model,
      phase: 'starting',
      accumulatedText: '',
      accumulatedThought: '',
      stdoutBuf: '',
      stderrBuf: '',
      terminalEmitted: false,
      finalized: false,
    };
    this.activeRuns.set(runId, active);
    this.ensureWatchdog();

    this.emitEvent({
      type: 'run_started',
      runId,
      conversationId: options.conversationId,
      cwd,
      model: options.model,
      timestamp: new Date().toISOString(),
    });

    proc.stdout.setEncoding('utf8');
    proc.stdout.on('data', (chunk: string) => {
      active.lastActivityAtMs = Date.now();
      active.stdoutBuf += chunk;
      let newlineIdx: number;
      while ((newlineIdx = active.stdoutBuf.indexOf('\n')) !== -1) {
        const line = active.stdoutBuf.slice(0, newlineIdx).trim();
        active.stdoutBuf = active.stdoutBuf.slice(newlineIdx + 1);
        if (!line) continue;
        this.handleJsonLine(active, line);
      }
    });

    proc.stderr.setEncoding('utf8');
    proc.stderr.on('data', (chunk: string) => {
      active.stderrBuf += chunk;
    });

    proc.on('error', (err) => {
      this.clearRunTimers(active);
      const wasActive = this.activeRuns.delete(runId);
      this.maybeStopWatchdog();
      if (active.finalized || active.terminalEmitted || !wasActive) return;
      active.finalized = true;
      active.terminalEmitted = true;
      this.emitEvent({
        type: 'error',
        runId,
        conversationId: active.conversationId,
        error: `Failed to launch agy CLI: ${err.message}`,
        timestamp: new Date().toISOString(),
        activeRuns: this.getActiveRunSnapshot(),
      });
    });

    proc.on('exit', (code, signal) => {
      if (active.finalized || active.exitFallbackTimer) return;
      // Wait briefly for stdout to flush and 'close' to fire; if a grandchild inherited stdio, force-finalize
      active.exitFallbackTimer = setTimeout(() => {
        active.exitFallbackTimer = undefined;
        this.finalizeRun(active, code, signal);
        try {
          proc.stdout.destroy();
          proc.stderr.destroy();
        } catch {
          // ignore
        }
      }, EXIT_CLOSE_GRACE_MS);
      active.exitFallbackTimer.unref();
    });

    proc.on('close', (code, signal) => {
      this.finalizeRun(active, code, signal);
    });

    return { runId };
  }

  public abortRun(runId: string): boolean {
    const active = this.activeRuns.get(runId);
    if (!active) return false;
    active.terminalEmitted = true;
    active.finalized = true;
    this.clearRunTimers(active);
    this.activeRuns.delete(runId);
    this.maybeStopWatchdog();
    this.terminateProcessTree(active.proc);
    this.emitEvent({
      type: 'aborted',
      runId,
      conversationId: active.conversationId,
      timestamp: new Date().toISOString(),
      activeRuns: this.getActiveRunSnapshot(),
    });
    return true;
  }

  private clearRunTimers(active: ActiveRun): void {
    if (active.postResultKillTimer) {
      clearTimeout(active.postResultKillTimer);
      active.postResultKillTimer = undefined;
    }
    if (active.exitFallbackTimer) {
      clearTimeout(active.exitFallbackTimer);
      active.exitFallbackTimer = undefined;
    }
  }

  private terminateProcessTree(proc: ChildProcessByStdio<null, Readable, Readable>): void {
    const pid = proc.pid;
    try {
      proc.kill('SIGTERM');
    } catch {
      // ignore
    }
    if (process.platform === 'win32' && typeof pid === 'number' && pid > 0) {
      try {
        const killer = spawn('taskkill', ['/PID', String(pid), '/T', '/F'], {
          windowsHide: true,
          stdio: 'ignore',
        });
        killer.unref();
      } catch {
        // ignore
      }
    }
  }

  private finalizeRun(active: ActiveRun, code: number | null, signal: NodeJS.Signals | null): void {
    if (active.finalized) return;
    active.finalized = true;
    this.clearRunTimers(active);

    if (active.stdoutBuf.trim()) {
      const leftover = active.stdoutBuf.trim();
      active.stdoutBuf = '';
      this.handleJsonLine(active, leftover);
    }

    this.activeRuns.delete(active.runId);
    this.maybeStopWatchdog();

    if (active.terminalEmitted) return;
    active.terminalEmitted = true;

    const now = new Date().toISOString();
    const remaining = this.getActiveRunSnapshot();
    if (signal === 'SIGTERM' || signal === 'SIGKILL') {
      this.emitEvent({
        type: 'aborted',
        runId: active.runId,
        conversationId: active.conversationId,
        timestamp: now,
        activeRuns: remaining,
      });
    } else if (code !== 0 && code !== null) {
      this.emitEvent({
        type: 'error',
        runId: active.runId,
        conversationId: active.conversationId,
        error: active.stderrBuf.trim() || `agy exited with code ${code}`,
        timestamp: now,
        activeRuns: remaining,
      });
    } else {
      this.emitEvent({
        type: 'result',
        runId: active.runId,
        conversationId: active.conversationId,
        text: active.accumulatedText || undefined,
        state: 'SUCCESS',
        timestamp: now,
        activeRuns: remaining,
      });
    }
  }

  private handleJsonLine(active: ActiveRun, line: string): void {
    try {
      const msg = JSON.parse(line) as Record<string, unknown>;
      const event = String(msg.event ?? '');
      const now = new Date().toISOString();
      active.lastActivityAtMs = Date.now();

      if (event === 'init') {
        const convId = String(msg.conversation_id ?? active.conversationId ?? '');
        if (convId) active.conversationId = convId;
        const initObj = (msg.init ?? {}) as Record<string, unknown>;
        this.emitEvent({
          type: 'init',
          runId: active.runId,
          conversationId: active.conversationId,
          model: typeof initObj.model === 'string' ? initObj.model : undefined,
          cwd: typeof initObj.cwd === 'string' ? initObj.cwd : active.workspace,
          timestamp: now,
        });
        return;
      }

      if (event === 'step_update') {
        const su = (msg.step_update ?? {}) as Record<string, unknown>;
        const convId = String(su.conversation_id ?? active.conversationId ?? '');
        if (convId) active.conversationId = convId;
        const stepIndex = Number(su.step_index ?? 0);
        const stepType = String(su.step_type ?? '');
        const state = String(su.state ?? '');

        if (typeof su.thinking_delta === 'string' && su.thinking_delta.length > 0) {
          active.phase = 'thinking';
          active.accumulatedThought += su.thinking_delta;
          this.emitEvent({
            type: 'thought_delta',
            runId: active.runId,
            conversationId: active.conversationId,
            stepIndex,
            stepType,
            state,
            thought: su.thinking_delta,
            timestamp: now,
          });
        }

        if (typeof su.text_delta === 'string' && su.text_delta.length > 0) {
          active.phase = 'responding';
          active.accumulatedText += su.text_delta;
          this.emitEvent({
            type: 'text_delta',
            runId: active.runId,
            conversationId: active.conversationId,
            stepIndex,
            stepType,
            state,
            text: su.text_delta,
            timestamp: now,
          });
        }

        if (stepType && stepType !== 'user_input' && stepType !== 'agent_response') {
          const toolName = String(su.tool_name ?? su.name ?? stepType);
          active.phase = 'tool';
          active.lastTool = toolName;
          const toolArgs = su.tool_args
            ? JSON.stringify(su.tool_args)
            : typeof su.summary === 'string'
              ? su.summary
              : undefined;
          this.emitEvent({
            type: 'tool_step',
            runId: active.runId,
            conversationId: active.conversationId,
            stepIndex,
            stepType,
            state,
            toolName,
            toolArgs,
            timestamp: now,
          });
        }

        if (state === 'DONE' && stepType === 'agent_response') {
          const u = (su.usage ?? null) as Record<string, unknown> | null;
          this.emitEvent({
            type: 'step_done',
            runId: active.runId,
            conversationId: active.conversationId,
            stepIndex,
            stepType,
            state,
            durationSeconds: typeof su.duration_seconds === 'number' ? su.duration_seconds : undefined,
            usage: u
              ? {
                  inputTokens: Number(u.input_tokens ?? 0),
                  outputTokens: Number(u.output_tokens ?? 0),
                  thinkingTokens: Number(u.thinking_tokens ?? 0),
                  cacheReadTokens: Number(u.cache_read_tokens ?? 0),
                  totalTokens: Number(u.total_tokens ?? 0),
                }
              : undefined,
            timestamp: now,
          });
        }
        return;
      }

      if (event === 'result') {
        const resObj = (msg.result ?? {}) as Record<string, unknown>;
        const convId = String(resObj.conversation_id ?? active.conversationId ?? '');
        if (convId) active.conversationId = convId;
        const u = (resObj.usage ?? null) as Record<string, unknown> | null;

        // Remove from activeRuns immediately before emitting 'result' so /api/runs/active never returns a finished run
        active.terminalEmitted = true;
        this.activeRuns.delete(active.runId);
        this.maybeStopWatchdog();

        if (!active.postResultKillTimer && !active.finalized) {
          active.postResultKillTimer = setTimeout(() => {
            active.postResultKillTimer = undefined;
            if (!active.finalized) {
              this.terminateProcessTree(active.proc);
            }
          }, POST_RESULT_EXIT_GRACE_MS);
          active.postResultKillTimer.unref();
        }

        this.emitEvent({
          type: 'result',
          runId: active.runId,
          conversationId: active.conversationId,
          text: typeof resObj.response === 'string' ? resObj.response : undefined,
          state: String(resObj.status ?? 'SUCCESS'),
          durationSeconds: typeof resObj.duration_seconds === 'number' ? resObj.duration_seconds : undefined,
          usage: u
            ? {
                inputTokens: Number(u.input_tokens ?? 0),
                outputTokens: Number(u.output_tokens ?? 0),
                thinkingTokens: Number(u.thinking_tokens ?? 0),
                cacheReadTokens: Number(u.cache_read_tokens ?? 0),
                totalTokens: Number(u.total_tokens ?? 0),
              }
            : undefined,
          timestamp: now,
          activeRuns: this.getActiveRunSnapshot(),
        });
      }
    } catch {
      // Ignore non-JSON diagnostic lines
    }
  }

  private emitEvent(ev: StreamEvent): void {
    this.emit('stream', ev);
  }
}
