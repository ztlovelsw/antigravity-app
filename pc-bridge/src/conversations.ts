import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { AGY_DATA_DIR } from './config.js';
import { isPathWithinRoot } from './workspace.js';

const SUMMARIES_DB_PATH = path.join(AGY_DATA_DIR, 'conversation_summaries.db');
const BRAIN_DIR = path.join(AGY_DATA_DIR, 'brain');
const ANNOTATIONS_DIR = path.join(AGY_DATA_DIR, 'annotations');

const PLACEHOLDER_TITLE_RE = /^untitled(\s+conversation)?$/i;
const TRIVIAL_PROMPT_RE = /^(hi|hello|hey|yo|ping|test|ok|okay|你好|您好|在吗|在么|继续|好的|谢谢|thanks?|thx)[!！?？.。~～\s]*$/i;
const UPLOAD_BLOCK_HEADER = '用户从手机端上传了以下附件';

export interface ConversationSummary {
  id: string;
  title: string;
  preview: string;
  stepCount: number;
  lastModifiedTime: string;
  workspaces: string[];
  status: string;
  notFullyIdle: boolean;
  projectId: string;
}

export interface ChatMessageItem {
  id: string;
  stepIndex: number;
  role: 'user' | 'assistant' | 'tool' | 'system';
  type: string;
  content: string;
  thought?: string;
  toolName?: string;
  toolArgs?: string;
  toolOutput?: string;
  model?: string;
  status: string;
  createdAt: string;
  tokens?: {
    input: number;
    output: number;
    cacheRead: number;
  };
}

export interface ArtifactItem {
  name: string;
  relativePath: string;
  size: number;
  modifiedAt: string;
  isText: boolean;
}

function decodeWorkspaceUris(raw: string): string[] {
  try {
    const arr = JSON.parse(raw);
    if (!Array.isArray(arr)) return [];
    return arr
      .map((uri: unknown) => {
        if (typeof uri !== 'string') return '';
        if (uri.startsWith('file:///')) {
          const decoded = decodeURIComponent(uri.slice('file:///'.length));
          // Windows drive path like d:/Desktop/... -> D:\Desktop\...
          if (/^[a-zA-Z]:\//.test(decoded)) {
            return decoded[0].toUpperCase() + decoded.slice(1).replace(/\//g, '\\');
          }
          return decoded;
        }
        return uri;
      })
      .filter(Boolean);
  } catch {
    return [];
  }
}

function isPlaceholderTitle(raw: string): boolean {
  const trimmed = raw.trim();
  return !trimmed || PLACEHOLDER_TITLE_RE.test(trimmed);
}

function isTrivialPrompt(raw: string): boolean {
  const trimmed = raw.trim();
  return !trimmed || TRIVIAL_PROMPT_RE.test(trimmed);
}

function truncateText(text: string, maxChars: number): string {
  const chars = Array.from(text);
  if (chars.length <= maxChars) return text;
  return chars.slice(0, Math.max(1, maxChars - 1)).join('').trimEnd() + '…';
}

function cleanPromptSnippet(raw: string): string {
  if (!raw) return '';
  let text = cleanUserContent(raw);
  // Strip any leftover XML/system wrapper blocks (e.g. <t3_code_instructions>...</t3_code_instructions>)
  text = text
    .replace(/<t3_code_instructions>[\s\S]*?<\/t3_code_instructions>/gi, '')
    .replace(/<runtime_info>[\s\S]*?<\/runtime_info>/gi, '')
    .replace(/<\/?user_request>/gi, '')
    .trim();

  const uploadIdx = text.indexOf(UPLOAD_BLOCK_HEADER);
  if (uploadIdx >= 0) {
    const before = text.slice(0, uploadIdx).trim();
    if (before) {
      text = before;
    } else {
      const attMatch = text.match(/-\s*\[(图片|文件)\]\s*([^:\r\n]+)/);
      text = attMatch ? `${attMatch[1]}: ${attMatch[2].trim()}` : '附件消息';
    }
  }

  return text
    .replace(/\r\n/g, '\n')
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean)
    .join('\n')
    .trim();
}

function formatSingleLineTitle(raw: string, maxChars = 48): string {
  const cleaned = cleanPromptSnippet(raw);
  if (!cleaned) return '';
  const firstLine = cleaned.split('\n')[0].replace(/\s+/g, ' ').trim();
  return truncateText(firstLine, maxChars);
}

function decodePbtxtString(escaped: string): string {
  const bytes: number[] = [];
  for (let i = 0; i < escaped.length; i++) {
    const ch = escaped[i];
    if (ch === '\\' && i + 1 < escaped.length) {
      const next = escaped[i + 1];
      if (/[0-7]/.test(next)) {
        const oct = escaped.slice(i + 1, i + 4).match(/^[0-7]{1,3}/)?.[0] ?? next;
        bytes.push(parseInt(oct, 8));
        i += oct.length;
        continue;
      }
      i += 1;
      const map: Record<string, number> = { n: 10, r: 13, t: 9, '"': 34, '\\': 92, "'": 39 };
      if (map[next] !== undefined) {
        bytes.push(map[next]);
      } else {
        for (const b of Buffer.from(next, 'utf8')) bytes.push(b);
      }
    } else {
      for (const b of Buffer.from(ch, 'utf8')) bytes.push(b);
    }
  }
  return Buffer.from(bytes).toString('utf8');
}

function readAnnotationTitle(conversationId: string): string {
  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) return '';
  const annPath = path.join(ANNOTATIONS_DIR, `${conversationId}.pbtxt`);
  if (!fs.existsSync(annPath)) return '';
  try {
    const content = fs.readFileSync(annPath, 'utf8');
    const match = content.match(/^\s*title\s*:\s*"((?:\\.|[^"\\])*)"/m);
    if (!match) return '';
    return decodePbtxtString(match[1]).trim();
  } catch {
    return '';
  }
}

function extractCandidatePromptsFromFts(db: DatabaseSync, conversationId: string): string[] {
  try {
    const rows = db
      .prepare(`
        SELECT user_body
        FROM conversations_fts
        WHERE conversation_id = ?
        ORDER BY chunk_index ASC
        LIMIT 2
      `)
      .all(conversationId) as Array<{ user_body?: unknown }>;
    const candidates: string[] = [];
    let skippingUploadBlock = false;
    for (const row of rows) {
      const body = String(row.user_body ?? '');
      for (const rawLine of body.split(/\r?\n/)) {
        const line = rawLine.trim();
        if (!line) {
          skippingUploadBlock = false;
          continue;
        }
        if (line.startsWith(UPLOAD_BLOCK_HEADER)) {
          skippingUploadBlock = true;
          continue;
        }
        if (skippingUploadBlock && /^-\s*\[(图片|文件)\]/.test(line)) {
          continue;
        }
        skippingUploadBlock = false;
        const cleaned = cleanPromptSnippet(line);
        if (cleaned) candidates.push(cleaned);
      }
    }
    return candidates;
  } catch {
    return [];
  }
}

function extractFirstUserPromptFromTranscript(conversationId: string): string[] {
  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) return [];
  const logDir = path.join(BRAIN_DIR, conversationId, '.system_generated', 'logs');
  const compactPath = path.join(logDir, 'transcript.jsonl');
  const fullPath = path.join(logDir, 'transcript_full.jsonl');
  const filePath = fs.existsSync(compactPath) ? compactPath : fullPath;
  if (!fs.existsSync(filePath)) return [];

  try {
    const lines = fs.readFileSync(filePath, 'utf8').split(/\r?\n/);
    const candidates: string[] = [];
    for (let i = 0; i < lines.length && candidates.length < 5; i++) {
      const line = lines[i].trim();
      if (!line || !line.includes('"USER_INPUT"')) continue;
      try {
        const entry = JSON.parse(line) as Record<string, unknown>;
        if (entry.type === 'USER_INPUT') {
          const cleaned = cleanPromptSnippet(String(entry.content ?? ''));
          if (cleaned) candidates.push(cleaned);
        }
      } catch {
        // skip malformed line
      }
    }
    return candidates;
  } catch {
    return [];
  }
}

function resolveTitleAndPreview(
  db: DatabaseSync,
  conversationId: string,
  rawTitle: string,
  rawPreview: string,
  stepCount: number,
  workspaces: string[]
): { title: string; preview: string } {
  const trimmedTitle = rawTitle.trim();
  const cleanedPreview = cleanPromptSnippet(rawPreview);

  if (!isPlaceholderTitle(trimmedTitle)) {
    let finalPreview = cleanedPreview;
    if (!finalPreview || finalPreview.toLowerCase() === trimmedTitle.toLowerCase()) {
      const ftsPrompts = extractCandidatePromptsFromFts(db, conversationId);
      const substantive =
        ftsPrompts.find((p) => !isTrivialPrompt(p) && p.toLowerCase() !== trimmedTitle.toLowerCase()) ??
        ftsPrompts.find((p) => p.toLowerCase() !== trimmedTitle.toLowerCase()) ??
        '';
      finalPreview = substantive ? truncateText(substantive.replace(/\s+/g, ' '), 160) : '';
    } else {
      finalPreview = truncateText(finalPreview.replace(/\s+/g, ' '), 160);
    }
    return { title: trimmedTitle, preview: finalPreview };
  }

  const annotationTitle = readAnnotationTitle(conversationId);
  if (!isPlaceholderTitle(annotationTitle)) {
    const finalPreview =
      cleanedPreview && cleanedPreview.toLowerCase() !== annotationTitle.toLowerCase()
        ? truncateText(cleanedPreview.replace(/\s+/g, ' '), 160)
        : '';
    return { title: annotationTitle, preview: finalPreview };
  }

  let candidatePrompts: string[] = [];
  const needBetterPrompt = !cleanedPreview || (isTrivialPrompt(cleanedPreview) && stepCount > 2);
  if (needBetterPrompt) {
    candidatePrompts = extractCandidatePromptsFromFts(db, conversationId);
    if (candidatePrompts.length === 0) {
      candidatePrompts = extractFirstUserPromptFromTranscript(conversationId);
    }
  }

  const primaryPrompt =
    (needBetterPrompt
      ? candidatePrompts.find((p) => !isTrivialPrompt(p)) ?? cleanedPreview ?? candidatePrompts[0]
      : cleanedPreview) || '';

  const derivedTitle = formatSingleLineTitle(primaryPrompt, 48);
  if (derivedTitle) {
    const normalizedPrimary = primaryPrompt.replace(/\s+/g, ' ').trim();
    let finalPreview = '';
    if (normalizedPrimary.toLowerCase() !== derivedTitle.toLowerCase()) {
      finalPreview = truncateText(normalizedPrimary, 160);
    } else if (candidatePrompts.length > 0) {
      const extra = candidatePrompts.find(
        (p) => !isTrivialPrompt(p) && p.replace(/\s+/g, ' ').trim().toLowerCase() !== derivedTitle.toLowerCase()
      );
      if (extra) {
        finalPreview = truncateText(extra.replace(/\s+/g, ' '), 160);
      }
    }
    return { title: derivedTitle, preview: finalPreview };
  }

  const wsName = workspaces[0] ? path.basename(workspaces[0].replace(/[\\/]+$/, '')) : '';
  return {
    title: wsName ? `${wsName} · 新对话` : '未命名对话',
    preview: '',
  };
}

export function listConversations(options: { query?: string; limit?: number; workspace?: string } = {}): ConversationSummary[] {
  const limit = Math.min(Math.max(options.limit ?? 50, 1), 200);
  if (!fs.existsSync(SUMMARIES_DB_PATH)) return [];

  let db: DatabaseSync | null = null;
  try {
    db = new DatabaseSync(SUMMARIES_DB_PATH, { readOnly: true });
    let rows: Record<string, unknown>[] = [];

    if (options.query && options.query.trim()) {
      const q = options.query.trim();
      const like = `%${q}%`;
      const stmt = db.prepare(`
        SELECT conversation_id, title, preview, step_count, last_modified_time,
               workspace_uris, status, not_fully_idle, project_id
        FROM conversation_summaries
        WHERE parent_conversation_id = ''
          AND (
            title LIKE ?
            OR preview LIKE ?
            OR workspace_uris LIKE ?
            OR conversation_id IN (
              SELECT conversation_id FROM conversations_fts WHERE user_body LIKE ?
            )
          )
        ORDER BY last_modified_time DESC
        LIMIT ?
      `);
      rows = stmt.all(like, like, like, like, limit) as Record<string, unknown>[];
    } else {
      const stmt = db.prepare(`
        SELECT conversation_id, title, preview, step_count, last_modified_time,
               workspace_uris, status, not_fully_idle, project_id
        FROM conversation_summaries
        WHERE parent_conversation_id = ''
        ORDER BY last_modified_time DESC
        LIMIT ?
      `);
      rows = stmt.all(limit) as Record<string, unknown>[];
    }

    const mapped = rows.map<ConversationSummary>((r) => {
      const id = String(r.conversation_id ?? '');
      const status = String(r.status ?? '');
      const stepCount = Number(r.step_count ?? 0);
      const workspaces = decodeWorkspaceUris(String(r.workspace_uris ?? '[]'));
      const { title, preview } = resolveTitleAndPreview(
        db!,
        id,
        String(r.title ?? ''),
        String(r.preview ?? ''),
        stepCount,
        workspaces
      );
      return {
        id,
        title,
        preview,
        stepCount,
        lastModifiedTime: String(r.last_modified_time ?? ''),
        workspaces,
        status,
        notFullyIdle: Boolean(r.not_fully_idle) && status !== 'CASCADE_RUN_STATUS_IDLE',
        projectId: String(r.project_id ?? ''),
      };
    });

    if (options.workspace && options.workspace.trim()) {
      const target = options.workspace.trim().toLowerCase();
      return mapped.filter((c) => c.workspaces.some((w) => w.toLowerCase().includes(target)));
    }
    return mapped;
  } catch (err) {
    console.error('[conversations] DB read failed:', err);
    return [];
  } finally {
    try {
      db?.close();
    } catch {
      // ignore
    }
  }
}

export interface ConversationRunState {
  status: string;
  notFullyIdle: boolean;
  lastModifiedMs: number;
}

export function parseTimestampMs(raw: string): number {
  const trimmed = raw.trim();
  if (!trimmed) return 0;
  // Normalize SQLite timestamps like "2026-11-27 16:24:26.0850278+00:00"
  const normalized = trimmed.replace(' ', 'T').replace(/(\.\d{3})\d+/, '$1');
  const ms = Date.parse(normalized);
  return Number.isFinite(ms) ? ms : 0;
}

export function getConversationRunState(conversationId: string): ConversationRunState | null {
  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) return null;
  if (!fs.existsSync(SUMMARIES_DB_PATH)) return null;

  let db: DatabaseSync | null = null;
  try {
    db = new DatabaseSync(SUMMARIES_DB_PATH, { readOnly: true });
    const row = db
      .prepare(`
        SELECT status, not_fully_idle, last_modified_time
        FROM conversation_summaries
        WHERE conversation_id = ?
        LIMIT 1
      `)
      .get(conversationId) as Record<string, unknown> | undefined;
    if (!row) return null;
    const status = String(row.status ?? '');
    return {
      status,
      notFullyIdle: Boolean(row.not_fully_idle) && status !== 'CASCADE_RUN_STATUS_IDLE',
      lastModifiedMs: parseTimestampMs(String(row.last_modified_time ?? '')),
    };
  } catch {
    return null;
  } finally {
    try {
      db?.close();
    } catch {
      // ignore
    }
  }
}

function cleanUserContent(raw: string): string {
  const match = raw.match(/<USER_REQUEST>\s*([\s\S]*?)\s*<\/USER_REQUEST>/);
  if (match) return match[1].trim();
  return raw
    .replace(/<ADDITIONAL_METADATA>[\s\S]*?<\/ADDITIONAL_METADATA>/g, '')
    .replace(/<USER_SETTINGS_CHANGE>[\s\S]*?<\/USER_SETTINGS_CHANGE>/g, '')
    .trim();
}

export interface TranscriptPage {
  messages: ChatMessageItem[];
  hasMore: boolean;
  nextBeforeStep: number | null;
  totalCount: number;
}

interface CachedTranscript {
  mtimeMs: number;
  size: number;
  messages: ChatMessageItem[];
}

const TRANSCRIPT_CACHE_MAX = 64;
const transcriptCache = new Map<string, CachedTranscript>();
let transcriptCacheHits = 0;
let transcriptCacheMisses = 0;

export function clearTranscriptCache(): void {
  transcriptCache.clear();
  transcriptCacheHits = 0;
  transcriptCacheMisses = 0;
}

export function getTranscriptCacheStats(): { hits: number; misses: number; size: number } {
  return {
    hits: transcriptCacheHits,
    misses: transcriptCacheMisses,
    size: transcriptCache.size,
  };
}

function parseTranscriptLines(conversationId: string, rawLines: string[]): ChatMessageItem[] {
  const messages: ChatMessageItem[] = [];

  for (let i = 0; i < rawLines.length; i++) {
    try {
      const entry = JSON.parse(rawLines[i]) as Record<string, unknown>;
      const stepIndex = Number(entry.step_index ?? i);
      const type = String(entry.type ?? '');
      const status = String(entry.status ?? 'DONE');
      const createdAt = String(entry.created_at ?? '');

      if (type === 'USER_INPUT') {
        const cleaned = cleanUserContent(String(entry.content ?? ''));
        if (!cleaned) continue;
        messages.push({
          id: `${conversationId}-${stepIndex}`,
          stepIndex,
          role: 'user',
          type,
          content: cleaned,
          status,
          createdAt,
        });
      } else if (type === 'PLANNER_RESPONSE' || type === 'AGENT_RESPONSE') {
        const content = String(entry.content ?? '').trim();
        const thought = typeof entry.thinking === 'string'
          ? entry.thinking
          : typeof entry.thought === 'string'
            ? entry.thought
            : undefined;
        const toolCalls = Array.isArray(entry.tool_calls) ? entry.tool_calls : [];

        if (content || thought) {
          messages.push({
            id: `${conversationId}-${stepIndex}`,
            stepIndex,
            role: 'assistant',
            type,
            content,
            thought,
            model: typeof entry.model === 'string' ? entry.model : undefined,
            status,
            createdAt,
            tokens:
              typeof entry.input_tokens === 'number' || typeof entry.output_tokens === 'number'
                ? {
                    input: Number(entry.input_tokens ?? 0),
                    output: Number(entry.output_tokens ?? 0),
                    cacheRead: Number(entry.cache_read_tokens ?? 0),
                  }
                : undefined,
          });
        }

        for (let tIdx = 0; tIdx < toolCalls.length; tIdx++) {
          const tc = toolCalls[tIdx] as Record<string, unknown>;
          const toolName = String(tc.name ?? tc.tool_name ?? 'tool');
          const toolArgs =
            typeof tc.arguments === 'string'
              ? tc.arguments
              : tc.args
                ? JSON.stringify(tc.args, null, 2)
                : '';
          messages.push({
            id: `${conversationId}-${stepIndex}-tc-${tIdx}`,
            stepIndex,
            role: 'tool',
            type: 'TOOL_CALL',
            content: toolName,
            toolName,
            toolArgs: toolArgs.slice(0, 1500),
            status,
            createdAt,
          });
        }
      } else if (type.includes('TOOL') || type.includes('COMMAND') || type.includes('FILE')) {
        const toolName = String(entry.tool_name ?? entry.name ?? type);
        const output = String(entry.output ?? entry.content ?? entry.summary ?? '').slice(0, 2000);
        messages.push({
          id: `${conversationId}-${stepIndex}`,
          stepIndex,
          role: 'tool',
          type,
          content: output || toolName,
          toolName,
          toolOutput: output,
          status,
          createdAt,
        });
      }
    } catch {
      // skip malformed line
    }
  }
  return messages;
}

export function paginateMessages(
  allMessages: ChatMessageItem[],
  options: { limit?: number; beforeStep?: number } = {}
): TranscriptPage {
  const totalCount = allMessages.length;
  let filtered = allMessages;
  if (typeof options.beforeStep === 'number' && Number.isFinite(options.beforeStep)) {
    filtered = filtered.filter((m) => m.stepIndex < options.beforeStep!);
  }
  if (typeof options.limit === 'number' && Number.isFinite(options.limit) && options.limit > 0) {
    const clamped = Math.min(Math.max(Math.floor(options.limit), 1), 500);
    let startIdx = Math.max(0, filtered.length - clamped);
    // Align page boundary to complete steps so multi-row steps sharing stepIndex are never split or skipped
    if (startIdx > 0 && filtered[startIdx].stepIndex === filtered[startIdx - 1].stepIndex) {
      const boundaryStep = filtered[startIdx].stepIndex;
      while (startIdx > 0 && filtered[startIdx - 1].stepIndex === boundaryStep) {
        startIdx -= 1;
      }
    }
    const page = filtered.slice(startIdx);
    const hasMore = startIdx > 0;
    const nextBeforeStep = hasMore && page.length > 0 ? page[0].stepIndex : null;
    return { messages: page, hasMore, nextBeforeStep, totalCount };
  }
  return { messages: filtered, hasMore: false, nextBeforeStep: null, totalCount };
}

async function getParsedTranscriptCached(conversationId: string, filePath: string): Promise<ChatMessageItem[]> {
  const st = await fsp.stat(filePath);
  const cached = transcriptCache.get(filePath);
  if (cached && cached.mtimeMs === st.mtimeMs && cached.size === st.size) {
    transcriptCacheHits += 1;
    transcriptCache.delete(filePath);
    transcriptCache.set(filePath, cached);
    return cached.messages;
  }
  transcriptCacheMisses += 1;
  const raw = await fsp.readFile(filePath, 'utf8');
  const rawLines = raw.split(/\r?\n/).filter((l) => l.trim());
  const allMessages = parseTranscriptLines(conversationId, rawLines);
  transcriptCache.delete(filePath);
  transcriptCache.set(filePath, {
    mtimeMs: st.mtimeMs,
    size: st.size,
    messages: allMessages,
  });
  if (transcriptCache.size > TRANSCRIPT_CACHE_MAX) {
    const oldestKey = transcriptCache.keys().next().value;
    if (oldestKey) transcriptCache.delete(oldestKey);
  }
  return allMessages;
}

export async function getConversationTranscriptPage(
  conversationId: string,
  options: { limit?: number; beforeStep?: number; brainDir?: string } = {}
): Promise<TranscriptPage> {
  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) {
    return { messages: [], hasMore: false, nextBeforeStep: null, totalCount: 0 };
  }
  const brainRoot = options.brainDir ?? BRAIN_DIR;
  const logDir = path.join(brainRoot, conversationId, '.system_generated', 'logs');
  const compactPath = path.join(logDir, 'transcript.jsonl');
  const fullPath = path.join(logDir, 'transcript_full.jsonl');
  const filePath = fs.existsSync(compactPath) ? compactPath : fullPath;
  if (!fs.existsSync(filePath)) {
    return { messages: [], hasMore: false, nextBeforeStep: null, totalCount: 0 };
  }

  try {
    const allMessages = await getParsedTranscriptCached(conversationId, filePath);
    return paginateMessages(allMessages, options);
  } catch {
    return { messages: [], hasMore: false, nextBeforeStep: null, totalCount: 0 };
  }
}

export function getConversationTranscript(conversationId: string): ChatMessageItem[] {
  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) return [];
  const logDir = path.join(BRAIN_DIR, conversationId, '.system_generated', 'logs');
  const compactPath = path.join(logDir, 'transcript.jsonl');
  const fullPath = path.join(logDir, 'transcript_full.jsonl');
  const filePath = fs.existsSync(compactPath) ? compactPath : fullPath;
  if (!fs.existsSync(filePath)) return [];

  const rawLines = fs.readFileSync(filePath, 'utf8').split(/\r?\n/).filter((l) => l.trim());
  return parseTranscriptLines(conversationId, rawLines);
}

export function listArtifacts(conversationId: string): ArtifactItem[] {
  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) return [];
  const convDir = path.join(BRAIN_DIR, conversationId);
  if (!fs.existsSync(convDir)) return [];
  const baseReal = fs.realpathSync(convDir);

  const results: ArtifactItem[] = [];
  const walk = (dir: string, relBase: string) => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      if (entry.name.startsWith('.')) continue; // skip .system_generated
      const full = path.join(dir, entry.name);
      let realFull: string;
      let stat: fs.Stats;
      try {
        realFull = fs.realpathSync(full);
        if (!isPathWithinRoot(baseReal, realFull)) continue;
        stat = fs.statSync(realFull);
      } catch {
        continue;
      }
      const rel = relBase ? `${relBase}/${entry.name}` : entry.name;
      if (stat.isDirectory()) {
        walk(realFull, rel);
      } else if (stat.isFile()) {
        const ext = path.extname(entry.name).toLowerCase();
        const isText = ['.md', '.txt', '.json', '.ts', '.js', '.kt', '.py', '.yaml', '.yml', '.xml', '.html', '.css', '.sh', '.ps1'].includes(ext);
        results.push({
          name: entry.name,
          relativePath: rel,
          size: stat.size,
          modifiedAt: stat.mtime.toISOString(),
          isText,
        });
      }
    }
  };
  walk(baseReal, '');
  return results.sort((a, b) => b.modifiedAt.localeCompare(a.modifiedAt));
}

export function readArtifact(
  conversationId: string,
  relativePath: string,
  brainDirOverride?: string
): { path: string; content: string; truncated?: boolean; size?: number } | null {
  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) return null;
  const rootBrain = brainDirOverride ?? BRAIN_DIR;
  const convDir = path.resolve(rootBrain, conversationId);
  if (!fs.existsSync(convDir)) return null;
  const baseReal = fs.realpathSync(convDir);
  const resolved = path.resolve(baseReal, relativePath);
  if (!isPathWithinRoot(baseReal, resolved) || resolved === baseReal) return null;
  if (!fs.existsSync(resolved)) return null;

  let targetReal: string;
  try {
    targetReal = fs.realpathSync(resolved);
  } catch {
    return null;
  }
  if (!isPathWithinRoot(baseReal, targetReal) || targetReal === baseReal) return null;

  const fd = fs.openSync(targetReal, 'r');
  try {
    const stat = fs.fstatSync(fd);
    if (!stat.isFile()) return null;
    const maxBytes = 200_000;
    const buf = Buffer.alloc(Math.min(stat.size, maxBytes));
    const readBytes = fs.readSync(fd, buf, 0, buf.length, 0);
    return {
      path: relativePath,
      content: buf.subarray(0, readBytes).toString('utf8'),
      truncated: stat.size > maxBytes,
      size: stat.size,
    };
  } finally {
    fs.closeSync(fd);
  }
}
