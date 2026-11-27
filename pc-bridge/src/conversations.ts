import fs from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { AGY_DATA_DIR } from './config.js';

const SUMMARIES_DB_PATH = path.join(AGY_DATA_DIR, 'conversation_summaries.db');
const BRAIN_DIR = path.join(AGY_DATA_DIR, 'brain');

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
          AND (title LIKE ? OR preview LIKE ? OR workspace_uris LIKE ?)
        ORDER BY last_modified_time DESC
        LIMIT ?
      `);
      rows = stmt.all(like, like, like, limit) as Record<string, unknown>[];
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

    const mapped = rows.map<ConversationSummary>((r) => ({
      id: String(r.conversation_id ?? ''),
      title: String(r.title || 'Untitled Conversation'),
      preview: String(r.preview || ''),
      stepCount: Number(r.step_count ?? 0),
      lastModifiedTime: String(r.last_modified_time ?? ''),
      workspaces: decodeWorkspaceUris(String(r.workspace_uris ?? '[]')),
      status: String(r.status ?? ''),
      notFullyIdle: Boolean(r.not_fully_idle),
      projectId: String(r.project_id ?? ''),
    }));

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

function cleanUserContent(raw: string): string {
  const match = raw.match(/<USER_REQUEST>\s*([\s\S]*?)\s*<\/USER_REQUEST>/);
  if (match) return match[1].trim();
  return raw
    .replace(/<ADDITIONAL_METADATA>[\s\S]*?<\/ADDITIONAL_METADATA>/g, '')
    .replace(/<USER_SETTINGS_CHANGE>[\s\S]*?<\/USER_SETTINGS_CHANGE>/g, '')
    .trim();
}

export function getConversationTranscript(conversationId: string): ChatMessageItem[] {
  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) return [];
  const logDir = path.join(BRAIN_DIR, conversationId, '.system_generated', 'logs');
  const compactPath = path.join(logDir, 'transcript.jsonl');
  const fullPath = path.join(logDir, 'transcript_full.jsonl');
  const filePath = fs.existsSync(compactPath) ? compactPath : fullPath;
  if (!fs.existsSync(filePath)) return [];

  const rawLines = fs.readFileSync(filePath, 'utf8').split(/\r?\n/).filter((l) => l.trim());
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

export function listArtifacts(conversationId: string): ArtifactItem[] {
  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) return [];
  const convDir = path.join(BRAIN_DIR, conversationId);
  if (!fs.existsSync(convDir)) return [];

  const results: ArtifactItem[] = [];
  const walk = (dir: string, relBase: string) => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      if (entry.name.startsWith('.')) continue; // skip .system_generated
      const full = path.join(dir, entry.name);
      const rel = relBase ? `${relBase}/${entry.name}` : entry.name;
      if (entry.isDirectory()) {
        walk(full, rel);
      } else if (entry.isFile()) {
        const stat = fs.statSync(full);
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
  walk(convDir, '');
  return results.sort((a, b) => b.modifiedAt.localeCompare(a.modifiedAt));
}

export function readArtifact(conversationId: string, relativePath: string): { path: string; content: string } | null {
  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) return null;
  const base = path.resolve(BRAIN_DIR, conversationId);
  const resolved = path.resolve(base, relativePath);
  if (!resolved.startsWith(base + path.sep)) return null;
  if (!fs.existsSync(resolved) || !fs.statSync(resolved).isFile()) return null;
  const content = fs.readFileSync(resolved, 'utf8');
  return { path: relativePath, content: content.slice(0, 200_000) };
}
