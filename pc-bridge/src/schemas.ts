export type RunMode = 'accept-edits' | 'auto' | 'plan';
export type RunEffort = 'low' | 'medium' | 'high' | 'xhigh' | 'max';

export interface ValidatedAttachmentInput {
  id?: string;
  name?: string;
  fullPath?: string;
  mimeType?: string;
  isImage?: boolean;
}

export interface ValidatedPromptRequest {
  runId?: string;
  prompt: string;
  conversationId?: string;
  workspace?: string;
  model?: string;
  mode?: RunMode;
  effort?: RunEffort;
  sandbox: boolean;
  skipPermissions: boolean;
  attachments: ValidatedAttachmentInput[];
}

const VALID_MODES = new Set<RunMode>(['accept-edits', 'auto', 'plan']);
const VALID_EFFORTS = new Set<RunEffort>(['low', 'medium', 'high', 'xhigh', 'max']);
const SAFE_ID_RE = /^[a-zA-Z0-9._-]{1,128}$/;

export function validatePromptRequest(raw: unknown): { ok: true; value: ValidatedPromptRequest } | { ok: false; error: string } {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    return { ok: false, error: 'Request payload must be a JSON object' };
  }
  const obj = raw as Record<string, unknown>;

  const prompt = typeof obj.prompt === 'string' ? obj.prompt.trim() : '';
  if (prompt.length > 200_000) {
    return { ok: false, error: 'Prompt exceeds maximum allowed length (200,000 chars)' };
  }

  let runId: string | undefined;
  if (obj.runId !== undefined && obj.runId !== null && obj.runId !== '') {
    if (typeof obj.runId !== 'string' || !SAFE_ID_RE.test(obj.runId.trim())) {
      return { ok: false, error: 'Invalid runId format' };
    }
    runId = obj.runId.trim();
  }

  let conversationId: string | undefined;
  if (obj.conversationId !== undefined && obj.conversationId !== null && obj.conversationId !== '') {
    if (typeof obj.conversationId !== 'string' || !SAFE_ID_RE.test(obj.conversationId.trim())) {
      return { ok: false, error: 'Invalid conversationId format' };
    }
    conversationId = obj.conversationId.trim();
  }

  const workspace =
    typeof obj.workspaceId === 'string' && obj.workspaceId.trim()
      ? obj.workspaceId.trim()
      : typeof obj.workspace === 'string' && obj.workspace.trim()
        ? obj.workspace.trim()
        : undefined;

  const model = typeof obj.model === 'string' && obj.model.trim() ? obj.model.trim().slice(0, 128) : undefined;

  let mode: RunMode | undefined;
  if (obj.mode !== undefined && obj.mode !== null && obj.mode !== '') {
    if (typeof obj.mode !== 'string' || !VALID_MODES.has(obj.mode as RunMode)) {
      return { ok: false, error: `Invalid mode: ${String(obj.mode)}` };
    }
    mode = obj.mode as RunMode;
  }

  let effort: RunEffort | undefined;
  if (obj.effort !== undefined && obj.effort !== null && obj.effort !== '') {
    if (typeof obj.effort !== 'string' || !VALID_EFFORTS.has(obj.effort as RunEffort)) {
      return { ok: false, error: `Invalid effort: ${String(obj.effort)}` };
    }
    effort = obj.effort as RunEffort;
  }

  const attachments: ValidatedAttachmentInput[] = [];
  if (obj.attachments !== undefined) {
    if (!Array.isArray(obj.attachments)) {
      return { ok: false, error: 'attachments must be an array' };
    }
    if (obj.attachments.length > 16) {
      return { ok: false, error: 'Too many attachments (max 16 per message)' };
    }
    for (const item of obj.attachments) {
      if (typeof item === 'string' && item.trim()) {
        attachments.push({ id: item.trim() });
        continue;
      }
      if (!item || typeof item !== 'object') {
        return { ok: false, error: 'Invalid attachment item' };
      }
      const rec = item as Record<string, unknown>;
      const id =
        typeof rec.id === 'string' && rec.id.trim()
          ? rec.id.trim()
          : typeof rec.attachmentId === 'string' && rec.attachmentId.trim()
            ? rec.attachmentId.trim()
            : undefined;
      attachments.push({
        id,
        name: typeof rec.name === 'string' ? rec.name.slice(0, 160) : undefined,
        fullPath: typeof rec.fullPath === 'string' ? rec.fullPath : undefined,
        mimeType: typeof rec.mimeType === 'string' ? rec.mimeType.slice(0, 120) : undefined,
        isImage: typeof rec.isImage === 'boolean' ? rec.isImage : undefined,
      });
    }
  }

  if (!prompt && attachments.length === 0) {
    return { ok: false, error: 'Prompt or attachments are required' };
  }

  return {
    ok: true,
    value: {
      runId,
      prompt,
      conversationId,
      workspace,
      model,
      mode,
      effort,
      sandbox: Boolean(obj.sandbox),
      skipPermissions: Boolean(obj.skipPermissions),
      attachments,
    },
  };
}

export type ParsedWsClientFrame =
  | { ok: true; value: Record<string, unknown> & { type: string } }
  | { ok: false; error: string };

export function parseWsClientFrame(rawText: string): ParsedWsClientFrame {
  let parsed: unknown;
  try {
    parsed = JSON.parse(rawText);
  } catch {
    return { ok: false, error: 'Malformed JSON frame' };
  }
  if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
    return { ok: false, error: 'WebSocket frame must be a JSON object' };
  }
  const obj = parsed as Record<string, unknown>;
  if (typeof obj.type !== 'string' || !obj.type.trim()) {
    return { ok: false, error: 'WebSocket frame must include a non-empty string type' };
  }
  return {
    ok: true,
    value: {
      ...obj,
      type: obj.type.trim(),
    },
  };
}
