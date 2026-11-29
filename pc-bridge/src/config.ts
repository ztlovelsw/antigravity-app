import { execFile } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);

export const AGY_DATA_DIR = path.join(os.homedir(), '.gemini', 'antigravity-cli');
export const AGY_SETTINGS_PATH = path.join(AGY_DATA_DIR, 'settings.json');
export const USER_SKILLS_DIR = path.join(os.homedir(), '.gemini', 'config', 'skills');
export const BUILTIN_SKILLS_DIR = path.join(AGY_DATA_DIR, 'builtin', 'skills');

export interface ModelItem {
  id: string;
  label: string;
  family: string;
}

export interface McpServerItem {
  name: string;
  type: string;
  status: string;
  enabled: boolean;
  target: string;
}

export interface PluginItem {
  name: string;
  enabled: boolean;
  version: string;
  components: string;
}

export interface SkillItem {
  name: string;
  description: string;
  source: 'user' | 'builtin';
  path: string;
}

export interface SlashCommandItem {
  command: string;
  description: string;
  category: 'builtin' | 'skill';
}

export interface AgySettings {
  model?: string;
  agentMode?: string;
  toolPermission?: string;
  artifactReviewPolicy?: string;
  trustedWorkspaces?: string[];
  permissions?: {
    allow?: string[];
    deny?: string[];
  };
  [key: string]: unknown;
}

const BUILTIN_SLASH_COMMANDS: SlashCommandItem[] = [
  { command: '/plan', description: '先制定分步实施方案，确认后再执行修改', category: 'builtin' },
  { command: '/goal', description: '长时自主目标模式，持续推进直至完成', category: 'builtin' },
  { command: '/boost', description: '深度思考、多视角规划与严格校验', category: 'builtin' },
  { command: '/grill-me', description: '交互式需求访谈，快速对齐设计决策', category: 'builtin' },
  { command: '/teamwork', description: '多智能体协同分工推进大型任务', category: 'builtin' },
  { command: '/compact', description: '压缩总结上下文以释放窗口空间', category: 'builtin' },
  { command: '/schedule', description: '创建定时周期任务或一次性提醒', category: 'builtin' },
  { command: '/browser', description: '网页浏览、检索与交互操作', category: 'builtin' },
  { command: '/learn', description: '沉淀复盘经验或环境配置以供后续复用', category: 'builtin' },
];

let cachedModels: { items: ModelItem[]; at: number } | null = null;
let inFlightModels: Promise<ModelItem[]> | null = null;
let cachedVersion: { value: string; at: number } | null = null;
let inFlightVersion: Promise<string> | null = null;

export function readSettings(): AgySettings {
  try {
    if (!fs.existsSync(AGY_SETTINGS_PATH)) return {};
    return JSON.parse(fs.readFileSync(AGY_SETTINGS_PATH, 'utf8')) as AgySettings;
  } catch {
    return {};
  }
}

export function updateSettings(patch: Partial<AgySettings>): AgySettings {
  const current = readSettings();
  const next: AgySettings = { ...current };

  if (typeof patch.model === 'string') next.model = patch.model;
  if (typeof patch.agentMode === 'string') next.agentMode = patch.agentMode;
  if (typeof patch.toolPermission === 'string') next.toolPermission = patch.toolPermission;
  if (typeof patch.artifactReviewPolicy === 'string') next.artifactReviewPolicy = patch.artifactReviewPolicy;
  if (Array.isArray(patch.trustedWorkspaces)) {
    next.trustedWorkspaces = Array.from(new Set(patch.trustedWorkspaces.filter((w) => typeof w === 'string' && w.trim())));
  }

  fs.mkdirSync(path.dirname(AGY_SETTINGS_PATH), { recursive: true });
  fs.writeFileSync(AGY_SETTINGS_PATH, JSON.stringify(next, null, 2) + '\n', 'utf8');
  return next;
}

export async function getAgyVersion(forceRefresh = false): Promise<string> {
  if (!forceRefresh && cachedVersion && Date.now() - cachedVersion.at < 5 * 60 * 1000) {
    return cachedVersion.value;
  }
  if (!forceRefresh && inFlightVersion) {
    return inFlightVersion;
  }
  const req = (async () => {
    try {
      const { stdout } = await execFileAsync('agy', ['--version'], { timeout: 5000, windowsHide: true });
      const value = stdout.trim() || 'unknown';
      cachedVersion = { value, at: Date.now() };
      return value;
    } catch {
      return cachedVersion?.value ?? 'unknown';
    }
  })().finally(() => {
    if (inFlightVersion === req) inFlightVersion = null;
  });
  inFlightVersion = req;
  return req;
}

export async function listModels(forceRefresh = false): Promise<ModelItem[]> {
  if (!forceRefresh && cachedModels && Date.now() - cachedModels.at < 5 * 60 * 1000) {
    return cachedModels.items;
  }
  if (!forceRefresh && inFlightModels) {
    return inFlightModels;
  }
  const req = (async () => {
    try {
      const { stdout } = await execFileAsync('agy', ['models'], { timeout: 15000, windowsHide: true });
      const items: ModelItem[] = [];
      for (const rawLine of stdout.split(/\r?\n/)) {
        const line = rawLine.trim();
        if (!line || line.startsWith('Fetching')) continue;
        const parts = line.split('\t');
        if (parts.length >= 2) {
          const id = parts[0].trim();
          const label = parts[1].trim();
          let family = 'Other';
          if (id.startsWith('gemini-4')) family = 'Gemini 4';
          else if (id.startsWith('gemini-pro-orchestrator')) family = 'Orchestrator';
          else if (id.startsWith('gemini-3')) family = 'Gemini 3.8';
          else if (id.startsWith('claude-')) family = 'Claude';
          else if (id.startsWith('gpt-')) family = 'GPT';
          items.push({ id, label, family });
        }
      }
      if (items.length > 0) {
        cachedModels = { items, at: Date.now() };
        return items;
      }
    } catch {
      // fallback below
    }
    return (
      cachedModels?.items ?? [
        { id: 'gemini-4-neon-high', label: 'Gemini 4 Neon (High)', family: 'Gemini 4' },
        { id: 'gemini-4-carbon-high', label: 'Gemini 4 Carbon (High)', family: 'Gemini 4' },
        { id: 'gemini-3.8-flash-high', label: 'Gemini 3.8 Flash (High)', family: 'Gemini 3.8' },
      ]
    );
  })().finally(() => {
    if (inFlightModels === req) inFlightModels = null;
  });
  inFlightModels = req;
  return req;
}

export async function listMcpServers(): Promise<McpServerItem[]> {
  try {
    const { stdout } = await execFileAsync('agy', ['mcp', 'list'], { timeout: 10000, windowsHide: true });
    const lines = stdout.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
    const items: McpServerItem[] = [];
    for (const line of lines) {
      if (line.startsWith('NAME') || line.startsWith('No MCP') || line.startsWith('---')) continue;
      const match = line.match(/^(\S+)\s+(\S+)\s+(enabled|disabled)\s+(.*)$/i);
      if (match) {
        items.push({
          name: match[1],
          type: match[2],
          status: match[3].toLowerCase(),
          enabled: match[3].toLowerCase() === 'enabled',
          target: match[4].trim(),
        });
      }
    }
    return items;
  } catch {
    return [];
  }
}

export async function setMcpEnabled(name: string, enabled: boolean): Promise<string> {
  const action = enabled ? 'enable' : 'disable';
  const { stdout, stderr } = await execFileAsync('agy', ['mcp', action, name], {
    timeout: 10000,
    windowsHide: true,
  });
  return (stdout || stderr).trim();
}

export async function addMcpServer(name: string, commandOrUrl: string, type: 'stdio' | 'http' | 'sse' = 'stdio'): Promise<string> {
  const args = ['mcp', 'add'];
  if (type !== 'stdio') {
    args.push('--transport', type, name, commandOrUrl);
  } else {
    const parts = commandOrUrl.trim().split(/\s+/);
    args.push(name, '--', ...parts);
  }
  const { stdout, stderr } = await execFileAsync('agy', args, { timeout: 10000, windowsHide: true });
  return (stdout || stderr).trim();
}

export async function removeMcpServer(name: string): Promise<string> {
  const { stdout, stderr } = await execFileAsync('agy', ['mcp', 'remove', name], {
    timeout: 10000,
    windowsHide: true,
  });
  return (stdout || stderr).trim();
}

export async function listPlugins(): Promise<PluginItem[]> {
  try {
    const { stdout } = await execFileAsync('agy', ['plugins', 'list'], { timeout: 10000, windowsHide: true });
    const lines = stdout.split(/\r?\n/);
    const items: PluginItem[] = [];
    let current: PluginItem | null = null;

    for (const raw of lines) {
      const m = raw.match(/^\s*-\s+(\S+)\s+\((enabled|disabled)(?:,\s*([^)]+))?\)/i);
      if (m) {
        current = {
          name: m[1],
          enabled: m[2].toLowerCase() === 'enabled',
          version: (m[3] || '').trim(),
          components: '',
        };
        items.push(current);
      } else if (current && raw.trim().startsWith('Components:')) {
        current.components = raw.trim().replace(/^Components:\s*/i, '');
      }
    }
    return items;
  } catch {
    return [];
  }
}

export async function setPluginEnabled(name: string, enabled: boolean): Promise<string> {
  const action = enabled ? 'enable' : 'disable';
  const { stdout, stderr } = await execFileAsync('agy', ['plugins', action, name], {
    timeout: 10000,
    windowsHide: true,
  });
  return (stdout || stderr).trim();
}

function stripYamlQuotes(raw: string): string {
  const trimmed = raw.trim();
  if (trimmed.length >= 2) {
    if (trimmed.startsWith('"') && trimmed.endsWith('"')) {
      return trimmed.slice(1, -1).replace(/\\"/g, '"').replace(/\\n/g, ' ').replace(/\\\\/g, '\\').trim();
    }
    if (trimmed.startsWith("'") && trimmed.endsWith("'")) {
      return trimmed.slice(1, -1).replace(/''/g, "'").trim();
    }
  }
  return trimmed;
}

function extractYamlField(yaml: string, fieldName: string): string | undefined {
  const lines = yaml.split(/\r?\n/);
  const keyPrefix = new RegExp(`^${fieldName}\\s*:\\s*(.*)$`);

  for (let i = 0; i < lines.length; i += 1) {
    const match = lines[i].match(keyPrefix);
    if (!match) continue;

    const rest = match[1].trim();
    // YAML block scalar: >, >-, >+, |, |-, |+ (with optional indent indicator digit)
    const blockMatch = rest.match(/^([>|])([+-]?\d*|\d*[+-]?)(?:\s+#.*)?$/);
    if (blockMatch) {
      const style = blockMatch[1];
      const blockLines: string[] = [];
      let blockIndent: number | null = null;

      for (let j = i + 1; j < lines.length; j += 1) {
        const line = lines[j];
        if (/^\s*$/.test(line)) {
          blockLines.push('');
          continue;
        }
        const indentMatch = line.match(/^(\s+)/);
        if (!indentMatch) break; // next top-level key
        const indentLen = indentMatch[1].length;
        if (blockIndent === null) blockIndent = indentLen;
        if (indentLen < blockIndent) break;
        blockLines.push(line.slice(blockIndent));
      }

      // Trim trailing blank lines
      while (blockLines.length > 0 && blockLines[blockLines.length - 1] === '') {
        blockLines.pop();
      }

      if (style === '>') {
        // Folded scalar: join consecutive non-empty lines with a space; preserve paragraph breaks
        const paragraphs: string[] = [];
        let current: string[] = [];
        for (const bl of blockLines) {
          if (bl.trim() === '') {
            if (current.length > 0) {
              paragraphs.push(current.join(' '));
              current = [];
            }
          } else {
            current.push(bl.trim());
          }
        }
        if (current.length > 0) paragraphs.push(current.join(' '));
        return paragraphs.join('\n').trim() || undefined;
      }

      return blockLines.join('\n').trim() || undefined;
    }

    // Inline or multi-line plain/quoted scalar
    const collected = [rest];
    for (let j = i + 1; j < lines.length; j += 1) {
      const nextLine = lines[j];
      if (/^\s*$/.test(nextLine)) break;
      if (!/^\s+/.test(nextLine)) break; // next top-level key
      collected.push(nextLine.trim());
    }
    const joined = collected.filter(Boolean).join(' ').trim();
    const cleaned = stripYamlQuotes(joined);
    return cleaned || undefined;
  }

  return undefined;
}

export function parseSkillFrontmatter(content: string): { name?: string; description?: string } {
  const m = content.match(/^---\r?\n([\s\S]*?)\r?\n---/);
  if (!m) return {};
  const yaml = m[1];
  return {
    name: extractYamlField(yaml, 'name'),
    description: extractYamlField(yaml, 'description'),
  };
}

function scanSkillsDir(dir: string, source: 'user' | 'builtin'): SkillItem[] {
  if (!fs.existsSync(dir)) return [];
  const items: SkillItem[] = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (!entry.isDirectory()) continue;
    const skillPath = path.join(dir, entry.name, 'SKILL.md');
    if (!fs.existsSync(skillPath)) continue;
    try {
      const content = fs.readFileSync(skillPath, 'utf8');
      const fm = parseSkillFrontmatter(content);
      items.push({
        name: fm.name || entry.name,
        description: fm.description || 'Antigravity Skill',
        source,
        path: skillPath,
      });
    } catch {
      // ignore unreadable skill
    }
  }
  return items;
}

export function listSkills(): SkillItem[] {
  const userSkills = scanSkillsDir(USER_SKILLS_DIR, 'user');
  const builtinSkills = scanSkillsDir(BUILTIN_SKILLS_DIR, 'builtin');
  const seen = new Set(userSkills.map((s) => s.name));
  return [...userSkills, ...builtinSkills.filter((s) => !seen.has(s.name))].sort((a, b) =>
    a.name.localeCompare(b.name)
  );
}

export function readSkillContent(name: string): { name: string; content: string } | null {
  const skills = listSkills();
  const match = skills.find((s) => s.name === name);
  if (!match) return null;
  return {
    name: match.name,
    content: fs.readFileSync(match.path, 'utf8'),
  };
}

export function listSlashCommands(): SlashCommandItem[] {
  const skills = listSkills().map<SlashCommandItem>((s) => ({
    command: `/${s.name}`,
    description: s.description.slice(0, 120),
    category: 'skill',
  }));
  return [...BUILTIN_SLASH_COMMANDS, ...skills];
}
