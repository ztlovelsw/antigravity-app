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
  { command: '/plan', description: 'Step-by-step planning before execution', category: 'builtin' },
  { command: '/goal', description: 'Autonomous long-running goal mode until complete', category: 'builtin' },
  { command: '/boost', description: 'Deep thinking, multi-perspective planning & verification', category: 'builtin' },
  { command: '/grill-me', description: 'Interactive design interview to align requirements', category: 'builtin' },
  { command: '/teamwork', description: 'Coordinate a team of autonomous agents together', category: 'builtin' },
  { command: '/compact', description: 'Summarize context to free up context window', category: 'builtin' },
  { command: '/schedule', description: 'Create a recurring cron job or one-time timer', category: 'builtin' },
  { command: '/browser', description: 'Web browsing, search, and browser interaction', category: 'builtin' },
  { command: '/learn', description: 'Persist lessons or setup fixes for future tasks', category: 'builtin' },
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

function parseSkillFrontmatter(content: string): { name?: string; description?: string } {
  const m = content.match(/^---\r?\n([\s\S]*?)\r?\n---/);
  if (!m) return {};
  const yaml = m[1];
  const nameMatch = yaml.match(/^name:\s*["']?([^\r\n"']+)["']?/m);
  const descMatch = yaml.match(/^description:\s*["']?([^\r\n"']+)["']?/m);
  return {
    name: nameMatch?.[1]?.trim(),
    description: descMatch?.[1]?.trim(),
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
