import { execFile } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { promisify } from 'node:util';
import { AGY_DATA_DIR } from './config.js';

const execFileAsync = promisify(execFile);

export interface ContextCategoryItem {
  key: string;
  label: string;
  tokens: number;
  percent: number | null;
}

export interface ContextUsageSummary {
  conversationId: string;
  available: boolean;
  modelName: string;
  usedTokens: number;
  maxTokens: number;
  usedPercent: number;
  freeTokens: number;
  inputTokens: number;
  cacheReadTokens: number;
  outputTokens: number;
  thinkingTokens: number;
  compactions: number;
  source: 'database' | 'transcript' | 'none';
  categories: ContextCategoryItem[];
}

export interface QuotaBucketItem {
  id: string;
  label: string;
  pool: 'gemini' | 'claude' | 'argon' | 'other';
  windowType: '5h' | 'weekly' | 'other';
  remainingFraction: number;
  remainingPercent: number;
  resetTimeMs: number | null;
  resetAtIso: string | null;
  lastUpdatedMs: number | null;
  status: 'active' | 'reset' | 'unknown';
  groupName?: string;
  modelsDescription?: string;
  description?: string;
}

export interface QuotaSummary {
  available: boolean;
  accountEmail: string;
  updatedAtMs: number | null;
  fetchedAtMs: number;
  source: 'cli' | 'cache' | 'powertools-fallback' | 'none';
  isStale: boolean;
  error?: string;
  buckets: QuotaBucketItem[];
}

// ---------- Minimal Protobuf Wire Reader for Antigravity gen_metadata ----------

type PbValue = number | Buffer;
type PbMap = Map<number, PbValue[]>;

function pbFields(bytes: Uint8Array | Buffer | null | undefined): PbMap {
  const data = Buffer.from(bytes || []);
  const result: PbMap = new Map();
  let offset = 0;

  const readVarint = (): bigint => {
    let value = 0n;
    for (let shift = 0n; shift < 70n && offset < data.length; shift += 7n) {
      const byte = data[offset++];
      value |= BigInt(byte & 127) << shift;
      if (!(byte & 128)) return value;
    }
    throw new Error('Invalid protobuf varint');
  };

  while (offset < data.length) {
    const key = Number(readVarint());
    const fieldNumber = key >>> 3;
    const wire = key & 7;
    if (!fieldNumber) break;
    let value: PbValue;
    if (wire === 0) {
      value = Number(BigInt.asIntN(64, readVarint()));
    } else if (wire === 1 || wire === 2 || wire === 5) {
      const len = wire === 2 ? Number(readVarint()) : wire === 1 ? 8 : 4;
      if (len < 0 || offset + len > data.length) break;
      value = data.subarray(offset, offset + len);
      offset += len;
    } else {
      break;
    }
    const existing = result.get(fieldNumber);
    if (existing) existing.push(value);
    else result.set(fieldNumber, [value]);
  }
  return result;
}

function pbFirstNum(map: PbMap, num: number, fallback = 0): number {
  const v = map.get(num)?.[0];
  return typeof v === 'number' && Number.isFinite(v) ? v : fallback;
}

function pbFirstBuf(map: PbMap, num: number): Buffer | null {
  const v = map.get(num)?.[0];
  return Buffer.isBuffer(v) ? v : null;
}

function pbNested(map: PbMap, num: number): PbMap {
  const buf = pbFirstBuf(map, num);
  return buf ? pbFields(buf) : new Map();
}

function pbString(map: PbMap, num: number): string {
  const buf = pbFirstBuf(map, num);
  return buf ? buf.toString('utf8') : '';
}

function inferModelMaxTokens(modelName: string): number {
  const lower = modelName.toLowerCase();
  if (lower.includes('gemini-4') || lower.includes('gemini 4')) return 512_000;
  if (lower.includes('gemini-3') || lower.includes('gemini 3') || lower.includes('gemini-2')) return 1_000_000;
  if (lower.includes('claude')) return 200_000;
  if (lower.includes('gpt')) return 128_000;
  return 512_000;
}

function decodeGenerationRow(bytes: Uint8Array) {
  const generation = pbFields(bytes);
  const chat = pbNested(generation, 1);
  const usage = pbNested(chat, 4);
  const start = pbNested(chat, 9);
  const context = pbNested(start, 10);
  const breakdown = pbNested(context, 3);

  const modelName = pbString(chat, 21) || pbString(chat, 19);
  const inputTokens = pbFirstNum(usage, 2, 0);
  const cacheReadTokens = pbFirstNum(usage, 5, 0);
  const outputTokens = pbFirstNum(usage, 3, 0);
  const thinkingTokens = pbFirstNum(usage, 9, 0);
  const providerInputTokens = usage.has(2) || usage.has(5) ? inputTokens + cacheReadTokens : 0;

  const ctxMax = pbFirstNum(context, 4, 0);
  const ctxUsed = pbFirstNum(context, 1, 0);
  const rawGroups = (breakdown.get(1) || [])
    .filter((v): v is Buffer => Buffer.isBuffer(v))
    .map((buf, idx) => {
      const group = pbFields(buf);
      return {
        key: `group-${idx}`,
        label: pbString(group, 1) || `Group ${idx + 1}`,
        tokens: pbFirstNum(group, 4, 0),
      };
    })
    .filter((g) => g.tokens > 0);

  return {
    modelName,
    providerInputTokens,
    inputTokens,
    cacheReadTokens,
    outputTokens,
    thinkingTokens,
    contextUsedTokens: ctxUsed,
    contextMaxTokens: ctxMax,
    rawGroups,
  };
}

export function getConversationContext(conversationId: string): ContextUsageSummary {
  const empty: ContextUsageSummary = {
    conversationId,
    available: false,
    modelName: '',
    usedTokens: 0,
    maxTokens: 512_000,
    usedPercent: 0,
    freeTokens: 512_000,
    inputTokens: 0,
    cacheReadTokens: 0,
    outputTokens: 0,
    thinkingTokens: 0,
    compactions: 0,
    source: 'none',
    categories: [],
  };

  if (!/^[a-zA-Z0-9_-]+$/.test(conversationId)) return empty;

  const dbPath = path.join(AGY_DATA_DIR, 'conversations', `${conversationId}.db`);
  if (fs.existsSync(dbPath)) {
    let db: DatabaseSync | null = null;
    try {
      db = new DatabaseSync(dbPath, { readOnly: true });
      db.exec('PRAGMA query_only=ON; PRAGMA busy_timeout=1000;');
      const rows = db.prepare('SELECT idx, data FROM gen_metadata ORDER BY idx').all() as Array<{
        idx: number;
        data: Uint8Array;
      }>;

      let compactions = 0;
      let prevUsed = 0;
      let latest: ReturnType<typeof decodeGenerationRow> | null = null;

      for (const row of rows) {
        try {
          const decoded = decodeGenerationRow(row.data);
          const used = decoded.providerInputTokens > 0 ? decoded.providerInputTokens : decoded.contextUsedTokens;
          if (used > 0) {
            if (prevUsed > 0 && used < prevUsed * 0.72 && prevUsed - used > 30_000) {
              compactions++;
            }
            prevUsed = used;
            latest = decoded;
          }
        } catch {
          // skip incomplete generation row
        }
      }

      if (latest) {
        const usedTokens = latest.providerInputTokens > 0 ? latest.providerInputTokens : latest.contextUsedTokens;
        const maxTokens =
          latest.contextMaxTokens > 0 && usedTokens <= latest.contextMaxTokens
            ? latest.contextMaxTokens
            : inferModelMaxTokens(latest.modelName);
        const usedPercent = maxTokens > 0 ? Number(((usedTokens / maxTokens) * 100).toFixed(1)) : 0;
        const freeTokens = Math.max(0, maxTokens - usedTokens);

        const rawSum = latest.rawGroups.reduce((s, g) => s + g.tokens, 0);
        const categories: ContextCategoryItem[] = latest.rawGroups.map((g) => {
          const scaled = rawSum > 0 ? Math.round((usedTokens * g.tokens) / rawSum) : g.tokens;
          return {
            key: g.key,
            label: g.label,
            tokens: scaled,
            percent: maxTokens > 0 ? Number(((scaled / maxTokens) * 100).toFixed(1)) : null,
          };
        });
        if (categories.length === 0 && usedTokens > 0) {
          categories.push({
            key: 'input',
            label: '输入上下文',
            tokens: usedTokens,
            percent: usedPercent,
          });
        }
        categories.push({
          key: 'free',
          label: '剩余空间',
          tokens: freeTokens,
          percent: maxTokens > 0 ? Number(((freeTokens / maxTokens) * 100).toFixed(1)) : null,
        });

        return {
          conversationId,
          available: true,
          modelName: latest.modelName,
          usedTokens,
          maxTokens,
          usedPercent,
          freeTokens,
          inputTokens: latest.inputTokens,
          cacheReadTokens: latest.cacheReadTokens,
          outputTokens: latest.outputTokens,
          thinkingTokens: latest.thinkingTokens,
          compactions,
          source: 'database',
          categories,
        };
      }
    } catch {
      // fall through to transcript fallback
    } finally {
      try {
        db?.close();
      } catch {
        // ignore
      }
    }
  }

  // Fallback: inspect transcript.jsonl latest PLANNER_RESPONSE
  const transcriptPath = path.join(AGY_DATA_DIR, 'brain', conversationId, '.system_generated', 'logs', 'transcript.jsonl');
  if (fs.existsSync(transcriptPath)) {
    try {
      const lines = fs.readFileSync(transcriptPath, 'utf8').split(/\r?\n/).filter(Boolean);
      for (let i = lines.length - 1; i >= 0; i--) {
        const step = JSON.parse(lines[i]) as Record<string, unknown>;
        if (step.type === 'PLANNER_RESPONSE') {
          const inputTokens = Number(step.input_tokens ?? 0);
          const cacheReadTokens = Number(step.cache_read_tokens ?? 0);
          const outputTokens = Number(step.output_tokens ?? 0);
          const usedTokens = inputTokens + cacheReadTokens;
          if (usedTokens > 0) {
            const modelName = String(step.model ?? '');
            const maxTokens = inferModelMaxTokens(modelName);
            const usedPercent = Number(((usedTokens / maxTokens) * 100).toFixed(1));
            const freeTokens = Math.max(0, maxTokens - usedTokens);
            return {
              conversationId,
              available: true,
              modelName,
              usedTokens,
              maxTokens,
              usedPercent,
              freeTokens,
              inputTokens,
              cacheReadTokens,
              outputTokens,
              thinkingTokens: 0,
              compactions: 0,
              source: 'transcript',
              categories: [
                { key: 'input', label: '上下文输入', tokens: usedTokens, percent: usedPercent },
                { key: 'free', label: '剩余空间', tokens: freeTokens, percent: Number(((freeTokens / maxTokens) * 100).toFixed(1)) },
              ],
            };
          }
        }
      }
    } catch {
      // ignore
    }
  }

  return empty;
}

// ---------- Quota & Reset Time Reader ----------

interface RawQuotaCheckpoint {
  atMs?: number;
  fraction?: number;
}

interface RawQuotaSample {
  id?: string;
  resetTimeMs?: number;
  active?: boolean;
  lastAt?: number;
  checkpoints?: RawQuotaCheckpoint[];
}

interface CliUsageBucket {
  id?: string;
  name?: string;
  description?: string;
  window?: string;
  remaining_fraction?: number;
  reset_time?: string;
}

interface CliUsageGroup {
  name?: string;
  description?: string;
  buckets?: CliUsageBucket[];
}

interface CliUsageOutput {
  status?: string;
  error?: string;
  command?: {
    name?: string;
    data?: {
      description?: string;
      groups?: CliUsageGroup[];
    };
  };
}

const LIVE_QUOTA_CACHE_TTL_MS = 90_000;
const LIVE_QUOTA_STALE_MS = 5 * 60_000;
const MIN_FORCE_REFRESH_COOLDOWN_MS = 4_000;
const POOL_ORDER: Record<QuotaBucketItem['pool'], number> = { gemini: 0, claude: 1, argon: 2, other: 3 };
const WINDOW_ORDER: Record<QuotaBucketItem['windowType'], number> = { '5h': 0, weekly: 1, other: 2 };

let liveQuotaCache: QuotaSummary | null = null;
let quotaCacheDirty = false;
let inFlightQuotaFetch: Promise<QuotaSummary> | null = null;
let lastCliError = '';

function classifyQuotaBucket(
  bucketId: string,
  groupName = '',
  explicitWindow = '',
): {
  label: string;
  pool: 'gemini' | 'claude' | 'argon' | 'other';
  windowType: '5h' | 'weekly' | 'other';
} {
  const lowerId = bucketId.toLowerCase();
  const combined = `${groupName} ${bucketId}`.toLowerCase();
  const winLower = explicitWindow.toLowerCase();
  const windowType: '5h' | 'weekly' | 'other' =
    winLower === 'weekly' || lowerId.includes('weekly')
      ? 'weekly'
      : winLower === '5h' || lowerId.includes('5h')
        ? '5h'
        : 'other';

  const windowLabel = windowType === 'weekly' ? '每周额度' : windowType === '5h' ? '5小时额度' : '额度';

  if (/\bargon\b/.test(combined)) {
    return { label: `Argon ${windowLabel}`, pool: 'argon', windowType };
  }
  if (/\b3p\b|claude|gpt/.test(combined)) {
    return { label: `Claude / GPT ${windowLabel}`, pool: 'claude', windowType };
  }
  if (/gemini/.test(combined)) {
    return { label: `Gemini ${windowLabel}`, pool: 'gemini', windowType };
  }
  const fallbackBase = groupName.trim() || bucketId;
  return { label: windowType === 'other' ? fallbackBase : `${fallbackBase} ${windowLabel}`, pool: 'other', windowType };
}

function formatQuotaPercent(fraction: number): number {
  const clamped = Math.max(0, Math.min(1, fraction));
  if (clamped >= 1) return 100;
  if (clamped <= 0) return 0;
  const rounded = Number((clamped * 100).toFixed(1));
  if (rounded >= 100) return 99.9;
  if (rounded <= 0) return 0.1;
  return rounded;
}

function sortQuotaBuckets(buckets: QuotaBucketItem[]): QuotaBucketItem[] {
  return buckets.sort(
    (a, b) => POOL_ORDER[a.pool] - POOL_ORDER[b.pool] || WINDOW_ORDER[a.windowType] - WINDOW_ORDER[b.windowType],
  );
}

function findPowertoolsDataDir(): string | null {
  const candidates = [
    path.join(os.homedir(), '.gemini', 'antigravity', 'plugin_data', 'agy-powertools'),
    path.join(AGY_DATA_DIR, 'plugin_data', 'agy-powertools'),
  ];
  let bestDir: string | null = null;
  let bestMtime = -1;
  for (const dir of candidates) {
    const sampleFile = path.join(dir, 'quota-samples.json');
    if (fs.existsSync(sampleFile)) {
      try {
        const mtime = fs.statSync(sampleFile).mtimeMs;
        if (mtime > bestMtime) {
          bestMtime = mtime;
          bestDir = dir;
        }
      } catch {
        if (!bestDir) bestDir = dir;
      }
    }
  }
  return bestDir;
}

function readTimelineEmail(dataDir: string | null): string {
  if (!dataDir) return '';
  try {
    const timelinePath = path.join(dataDir, 'account-timeline.json');
    if (fs.existsSync(timelinePath)) {
      const timeline = JSON.parse(fs.readFileSync(timelinePath, 'utf8')) as Array<{ email?: string; sinceMs?: number }>;
      if (Array.isArray(timeline) && timeline.length > 0) {
        const latest = [...timeline].sort((a, b) => Number(a.sinceMs ?? 0) - Number(b.sinceMs ?? 0)).at(-1);
        if (latest?.email) return String(latest.email).trim().toLowerCase();
      }
    }
  } catch {
    // ignore timeline parse error
  }
  return '';
}

/**
 * Reads the active Google account email logged by the latest agy CLI invocation.
 * Avoids touching raw OS credential blobs while keeping multi-account attribution accurate.
 */
function readActiveCliEmail(): string {
  const logDir = path.join(AGY_DATA_DIR, 'log');
  if (!fs.existsSync(logDir)) return '';
  try {
    const entries = fs
      .readdirSync(logDir, { withFileTypes: true })
      .filter((d) => d.isFile() && /^cli-.*\.log$/i.test(d.name))
      .map((d) => {
        const fullPath = path.join(logDir, d.name);
        try {
          return { fullPath, mtimeMs: fs.statSync(fullPath).mtimeMs };
        } catch {
          return null;
        }
      })
      .filter((x): x is { fullPath: string; mtimeMs: number } => x !== null)
      .sort((a, b) => b.mtimeMs - a.mtimeMs)
      .slice(0, 4);

    for (const entry of entries) {
      let fd: number | null = null;
      try {
        fd = fs.openSync(entry.fullPath, 'r');
        const buf = Buffer.allocUnsafe(24 * 1024);
        const bytesRead = fs.readSync(fd, buf, 0, buf.length, 0);
        const head = buf.subarray(0, bytesRead).toString('utf8');
        const matches = [...head.matchAll(/applyAuthResult:\s*email=([^\s,]+)/g)];
        const lastMatch = matches.at(-1)?.[1]?.trim().toLowerCase();
        if (lastMatch && lastMatch.includes('@')) return lastMatch;
      } catch {
        // ignore unreadable log
      } finally {
        if (fd !== null) {
          try {
            fs.closeSync(fd);
          } catch {
            // ignore
          }
        }
      }
    }
  } catch {
    // ignore log dir error
  }
  return '';
}

function parseCliJsonPayload(stdout: string): CliUsageOutput {
  const trimmed = stdout.trim();
  if (!trimmed) throw new Error('agy /usage returned empty output');
  try {
    return JSON.parse(trimmed) as CliUsageOutput;
  } catch {
    const firstBrace = trimmed.indexOf('{');
    const lastBrace = trimmed.lastIndexOf('}');
    if (firstBrace >= 0 && lastBrace > firstBrace) {
      return JSON.parse(trimmed.slice(firstBrace, lastBrace + 1)) as CliUsageOutput;
    }
    throw new Error('agy /usage returned non-JSON output');
  }
}

function normalizeCliUsage(output: CliUsageOutput, now: number): QuotaSummary {
  const groups = output?.command?.data?.groups;
  if (!Array.isArray(groups) || groups.length === 0) {
    throw new Error(output?.error || 'agy /usage did not return quota groups');
  }

  const buckets: QuotaBucketItem[] = [];
  for (const group of groups) {
    const groupName = typeof group?.name === 'string' ? group.name.trim() : '';
    const modelsDescription = typeof group?.description === 'string' ? group.description.trim() : '';
    for (const bucket of Array.isArray(group?.buckets) ? group.buckets : []) {
      const bucketId = typeof bucket?.id === 'string' ? bucket.id.trim() : '';
      const rawFrac =
        typeof bucket?.remaining_fraction === 'number' && Number.isFinite(bucket.remaining_fraction)
          ? Math.max(0, Math.min(1, bucket.remaining_fraction))
          : null;
      if (!bucketId || rawFrac == null) continue;

      const meta = classifyQuotaBucket(bucketId, groupName, typeof bucket?.window === 'string' ? bucket.window : '');
      const desc = typeof bucket?.description === 'string' ? bucket.description.trim() : '';

      // Borrowed from agy-powertools: epoch-0 / empty-desc at 100% means unstarted cycle (no reset countdown yet).
      const parsedReset = typeof bucket?.reset_time === 'string' ? Date.parse(bucket.reset_time) : Number.NaN;
      const resetTimeMs =
        !Number.isFinite(parsedReset) || parsedReset <= 0 || (rawFrac >= 1 && !desc) ? null : parsedReset;

      const status: QuotaBucketItem['status'] =
        resetTimeMs != null && resetTimeMs <= now ? 'reset' : 'active';

      buckets.push({
        id: bucketId,
        label: meta.label,
        pool: meta.pool,
        windowType: meta.windowType,
        remainingFraction: rawFrac,
        remainingPercent: formatQuotaPercent(rawFrac),
        resetTimeMs,
        resetAtIso: resetTimeMs != null ? new Date(resetTimeMs).toISOString() : null,
        lastUpdatedMs: now,
        status,
        ...(groupName ? { groupName } : {}),
        ...(modelsDescription ? { modelsDescription } : {}),
        ...(desc ? { description: desc } : {}),
      });
    }
  }

  if (buckets.length === 0) {
    throw new Error('agy /usage returned empty quota buckets');
  }

  const accountEmail = readActiveCliEmail() || readTimelineEmail(findPowertoolsDataDir());
  return {
    available: true,
    accountEmail,
    updatedAtMs: now,
    fetchedAtMs: now,
    source: 'cli',
    isStale: false,
    buckets: sortQuotaBuckets(buckets),
  };
}

function getPowertoolsFallbackQuota(now = Date.now(), cliError = ''): QuotaSummary {
  const dataDir = findPowertoolsDataDir();
  const cliEmail = readActiveCliEmail();
  if (!dataDir) {
    return {
      available: false,
      accountEmail: cliEmail,
      updatedAtMs: null,
      fetchedAtMs: now,
      source: 'none',
      isStale: true,
      ...(cliError ? { error: cliError } : {}),
      buckets: [],
    };
  }

  let accountEmail = cliEmail || readTimelineEmail(dataDir);

  let samples: RawQuotaSample[] = [];
  try {
    const parsed = JSON.parse(fs.readFileSync(path.join(dataDir, 'quota-samples.json'), 'utf8'));
    if (Array.isArray(parsed)) samples = parsed as RawQuotaSample[];
  } catch {
    return {
      available: false,
      accountEmail,
      updatedAtMs: null,
      fetchedAtMs: now,
      source: 'none',
      isStale: true,
      ...(cliError ? { error: cliError } : {}),
      buckets: [],
    };
  }

  const scoped = accountEmail
    ? samples.filter((s) => typeof s.id === 'string' && s.id.toLowerCase().startsWith(`${accountEmail}::`))
    : samples;
  const effectiveSamples = scoped.length > 0 ? scoped : samples;

  const latestByBucket = new Map<string, RawQuotaSample>();
  for (const sample of effectiveSamples) {
    if (!sample || typeof sample.id !== 'string') continue;
    const sepIdx = sample.id.indexOf('::');
    const bucketId = sepIdx >= 0 ? sample.id.slice(sepIdx + 2) : sample.id;
    if (!bucketId) continue;

    if (!accountEmail && sepIdx > 0) {
      accountEmail = sample.id.slice(0, sepIdx).toLowerCase();
    }

    const prev = latestByBucket.get(bucketId);
    const curLastAt = Number(sample.lastAt ?? 0);
    const prevLastAt = Number(prev?.lastAt ?? 0);
    const curReset = Number(sample.resetTimeMs ?? 0);
    const prevReset = Number(prev?.resetTimeMs ?? 0);
    if (!prev || curLastAt > prevLastAt || (curLastAt === prevLastAt && curReset > prevReset)) {
      latestByBucket.set(bucketId, sample);
    }
  }

  const buckets: QuotaBucketItem[] = [];
  let maxUpdatedAt: number | null = null;

  for (const [bucketId, sample] of latestByBucket.entries()) {
    const meta = classifyQuotaBucket(bucketId);
    const rawResetMs =
      typeof sample.resetTimeMs === 'number' && Number.isFinite(sample.resetTimeMs) && sample.resetTimeMs > 0
        ? sample.resetTimeMs
        : null;
    const lastAt = typeof sample.lastAt === 'number' && Number.isFinite(sample.lastAt) ? sample.lastAt : null;

    if (lastAt != null && (maxUpdatedAt == null || lastAt > maxUpdatedAt)) {
      maxUpdatedAt = lastAt;
    }

    const checkpoints = Array.isArray(sample.checkpoints) ? sample.checkpoints : [];
    const latestCp = checkpoints.length > 0 ? checkpoints[checkpoints.length - 1] : null;
    const rawFrac =
      typeof latestCp?.fraction === 'number' && Number.isFinite(latestCp.fraction)
        ? Math.max(0, Math.min(1, latestCp.fraction))
        : 1;

    const isReset = rawResetMs != null && rawResetMs <= now;
    const effectiveFraction = isReset ? 1 : rawFrac;
    const resetTimeMs = effectiveFraction >= 1 && isReset ? null : rawResetMs;

    buckets.push({
      id: bucketId,
      label: meta.label,
      pool: meta.pool,
      windowType: meta.windowType,
      remainingFraction: effectiveFraction,
      remainingPercent: formatQuotaPercent(effectiveFraction),
      resetTimeMs,
      resetAtIso: resetTimeMs != null ? new Date(resetTimeMs).toISOString() : null,
      lastUpdatedMs: lastAt,
      status: resetTimeMs == null ? (isReset ? 'reset' : 'unknown') : isReset ? 'reset' : 'active',
    });
  }

  return {
    available: buckets.length > 0,
    accountEmail,
    updatedAtMs: maxUpdatedAt,
    fetchedAtMs: now,
    source: buckets.length > 0 ? 'powertools-fallback' : 'none',
    isStale: true,
    ...(cliError ? { error: cliError } : {}),
    buckets: sortQuotaBuckets(buckets),
  };
}

async function fetchLiveQuotaFromCli(): Promise<QuotaSummary> {
  const { stdout } = await execFileAsync(
    'agy',
    ['--output-format', 'json', '--print-timeout', '25s', '--print=/usage'],
    {
      cwd: os.tmpdir(),
      timeout: 28_000,
      windowsHide: true,
      maxBuffer: 2 * 1024 * 1024,
    },
  );
  const parsed = parseCliJsonPayload(stdout);
  return normalizeCliUsage(parsed, Date.now());
}

function triggerBackgroundQuotaRefresh(): void {
  if (inFlightQuotaFetch) return;
  void getQuotaSummaryLive({ forceRefresh: true }).catch(() => {
    // errors recorded into lastCliError inside getQuotaSummaryLive
  });
}

export function invalidateQuotaCache(triggerRefresh = false): void {
  quotaCacheDirty = true;
  if (triggerRefresh) {
    triggerBackgroundQuotaRefresh();
  }
}

/**
 * Non-blocking quota snapshot for fast endpoints like /api/status.
 * Triggers an asynchronous live CLI refresh when cold, dirty, or stale.
 */
export function getQuotaSummary(now = Date.now()): QuotaSummary {
  if (liveQuotaCache) {
    const age = now - (liveQuotaCache.updatedAtMs ?? now);
    const needsRefresh = quotaCacheDirty || age > LIVE_QUOTA_CACHE_TTL_MS;
    if (needsRefresh) {
      triggerBackgroundQuotaRefresh();
    }
    return {
      ...liveQuotaCache,
      fetchedAtMs: now,
      source: 'cache',
      isStale: quotaCacheDirty || age > LIVE_QUOTA_STALE_MS,
      ...(lastCliError ? { error: lastCliError } : {}),
    };
  }

  triggerBackgroundQuotaRefresh();
  return getPowertoolsFallbackQuota(now, lastCliError);
}

/**
 * Live quota fetcher using `agy --print=/usage --output-format=json` (zero-token CLI command).
 * Deduplicates concurrent refreshes via singleflight and falls back cleanly on error.
 */
export async function getQuotaSummaryLive(options: { forceRefresh?: boolean } = {}): Promise<QuotaSummary> {
  const now = Date.now();
  const forceRefresh = Boolean(options.forceRefresh);

  if (liveQuotaCache) {
    const age = now - (liveQuotaCache.updatedAtMs ?? 0);
    if (!forceRefresh && !quotaCacheDirty && age < LIVE_QUOTA_CACHE_TTL_MS) {
      return {
        ...liveQuotaCache,
        fetchedAtMs: now,
        source: 'cache',
        isStale: false,
        ...(lastCliError ? { error: lastCliError } : {}),
      };
    }
    if (forceRefresh && !quotaCacheDirty && !inFlightQuotaFetch && age < MIN_FORCE_REFRESH_COOLDOWN_MS) {
      return {
        ...liveQuotaCache,
        fetchedAtMs: now,
        source: 'cache',
        isStale: false,
        ...(lastCliError ? { error: lastCliError } : {}),
      };
    }
  }

  if (inFlightQuotaFetch) {
    return inFlightQuotaFetch;
  }

  inFlightQuotaFetch = (async () => {
    try {
      const fresh = await fetchLiveQuotaFromCli();
      liveQuotaCache = fresh;
      quotaCacheDirty = false;
      lastCliError = '';
      return fresh;
    } catch (err: unknown) {
      const errMsg = err instanceof Error ? err.message : String(err);
      lastCliError = errMsg;
      const errNow = Date.now();
      if (liveQuotaCache) {
        return {
          ...liveQuotaCache,
          fetchedAtMs: errNow,
          source: 'cache',
          isStale: true,
          error: errMsg,
        };
      }
      return getPowertoolsFallbackQuota(errNow, errMsg);
    } finally {
      inFlightQuotaFetch = null;
    }
  })();

  return inFlightQuotaFetch;
}
