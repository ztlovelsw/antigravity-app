import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { EventEmitter } from 'node:events';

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
}

interface ActiveRun {
  runId: string;
  proc: ChildProcessWithoutNullStreams;
  conversationId?: string;
  workspace: string;
  startedAt: string;
  title: string;
  model?: string;
  phase: 'starting' | 'thinking' | 'tool' | 'responding';
  lastTool?: string;
  accumulatedText: string;
  accumulatedThought: string;
}

export class AgyRunner extends EventEmitter {
  private activeRuns = new Map<string, ActiveRun>();

  public getActiveRuns(): Array<{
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
  }> {
    return Array.from(this.activeRuns.values()).map((r) => ({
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
    }));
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

    const proc = spawn('agy', args, {
      cwd,
      windowsHide: true,
      env: { ...process.env },
    });

    const active: ActiveRun = {
      runId,
      proc,
      conversationId: options.conversationId,
      workspace: cwd,
      startedAt: new Date().toISOString(),
      title: options.prompt.trim().slice(0, 42) || (validAttachments[0]?.name ? `附件: ${validAttachments[0].name}` : '活跃任务'),
      model: options.model,
      phase: 'starting',
      accumulatedText: '',
      accumulatedThought: '',
    };
    this.activeRuns.set(runId, active);

    this.emitEvent({
      type: 'run_started',
      runId,
      conversationId: options.conversationId,
      cwd,
      model: options.model,
      timestamp: new Date().toISOString(),
    });

    let stdoutBuf = '';
    let stderrBuf = '';

    proc.stdout.setEncoding('utf8');
    proc.stdout.on('data', (chunk: string) => {
      stdoutBuf += chunk;
      let newlineIdx: number;
      while ((newlineIdx = stdoutBuf.indexOf('\n')) !== -1) {
        const line = stdoutBuf.slice(0, newlineIdx).trim();
        stdoutBuf = stdoutBuf.slice(newlineIdx + 1);
        if (!line) continue;
        this.handleJsonLine(active, line);
      }
    });

    proc.stderr.setEncoding('utf8');
    proc.stderr.on('data', (chunk: string) => {
      stderrBuf += chunk;
    });

    proc.on('error', (err) => {
      this.activeRuns.delete(runId);
      this.emitEvent({
        type: 'error',
        runId,
        conversationId: active.conversationId,
        error: `Failed to launch agy CLI: ${err.message}`,
        timestamp: new Date().toISOString(),
      });
    });

    proc.on('close', (code, signal) => {
      if (stdoutBuf.trim()) {
        this.handleJsonLine(active, stdoutBuf.trim());
      }
      const wasActive = this.activeRuns.delete(runId);
      if (!wasActive) return;

      if (signal === 'SIGTERM' || signal === 'SIGKILL') {
        this.emitEvent({
          type: 'aborted',
          runId,
          conversationId: active.conversationId,
          timestamp: new Date().toISOString(),
        });
      } else if (code !== 0) {
        this.emitEvent({
          type: 'error',
          runId,
          conversationId: active.conversationId,
          error: stderrBuf.trim() || `agy exited with code ${code}`,
          timestamp: new Date().toISOString(),
        });
      }
    });

    return { runId };
  }

  public abortRun(runId: string): boolean {
    const active = this.activeRuns.get(runId);
    if (!active) return false;
    this.activeRuns.delete(runId);
    try {
      active.proc.kill('SIGTERM');
    } catch {
      // ignore
    }
    this.emitEvent({
      type: 'aborted',
      runId,
      conversationId: active.conversationId,
      timestamp: new Date().toISOString(),
    });
    return true;
  }

  private handleJsonLine(active: ActiveRun, line: string): void {
    try {
      const msg = JSON.parse(line) as Record<string, unknown>;
      const event = String(msg.event ?? '');
      const now = new Date().toISOString();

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
