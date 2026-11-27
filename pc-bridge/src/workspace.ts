import { exec, execFile } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { promisify } from 'node:util';
import { readSettings, updateSettings } from './config.js';

const execFileAsync = promisify(execFile);
const execAsync = promisify(exec);

export interface FileEntry {
  name: string;
  relativePath: string;
  isDirectory: boolean;
  size: number;
  modifiedAt: string;
}

export interface HostDirectoryEntry {
  name: string;
  fullPath: string;
  isDrive: boolean;
  isTrusted: boolean;
}

export interface HostShortcut {
  label: string;
  path: string;
}

export interface HostDirectoryBrowseResult {
  currentPath: string;
  parentPath: string | null;
  isRootView: boolean;
  currentIsTrusted: boolean;
  shortcuts: HostShortcut[];
  entries: HostDirectoryEntry[];
}

export interface GitChange {
  status: string;
  path: string;
}

export interface GitOverview {
  isRepo: boolean;
  branch: string;
  changes: GitChange[];
  diff: string;
}

const IGNORED_DIRS = new Set(['node_modules', '.git', '.gradle', 'build', 'dist', '.idea', '__pycache__', '.next', 'target']);
const SYSTEM_HIDDEN_DIRS = new Set([
  '$recycle.bin',
  'system volume information',
  'config.msi',
  'recovery',
  '$winreagent',
  'perflogs',
]);

function normalizePathForCompare(p: string): string {
  const resolved = path.resolve(p).replace(/[\\/]+$/, '');
  return process.platform === 'win32' ? resolved.toLowerCase() : resolved;
}

export function getTrustedWorkspaces(): string[] {
  const settings = readSettings();
  const list = Array.isArray(settings.trustedWorkspaces) ? settings.trustedWorkspaces : [];
  const existing = list.filter((p) => typeof p === 'string' && fs.existsSync(p));
  const cwd = process.cwd();
  if (!existing.some((p) => normalizePathForCompare(p) === normalizePathForCompare(cwd))) {
    existing.unshift(cwd);
  }
  return existing;
}

function getHostShortcuts(): HostShortcut[] {
  const home = os.homedir();
  const candidates: HostShortcut[] = [
    { label: '用户目录', path: home },
    { label: '桌面', path: path.join(home, 'Desktop') },
    { label: '文档', path: path.join(home, 'Documents') },
    { label: '下载', path: path.join(home, 'Downloads') },
  ];

  // If current trusted workspaces live under another common parent (e.g., D:\Desktop), surface it too
  for (const ws of getTrustedWorkspaces()) {
    const parent = path.dirname(path.resolve(ws));
    if (parent && parent !== path.resolve(ws)) {
      const baseName = path.basename(parent);
      if (baseName) {
        candidates.push({ label: baseName, path: parent });
      }
    }
  }

  const seen = new Set<string>();
  const shortcuts: HostShortcut[] = [];
  for (const item of candidates) {
    try {
      const resolved = path.resolve(item.path);
      const key = normalizePathForCompare(resolved);
      if (seen.has(key)) continue;
      if (fs.existsSync(resolved) && fs.statSync(resolved).isDirectory()) {
        seen.add(key);
        shortcuts.push({ label: item.label, path: resolved });
      }
    } catch {
      // ignore inaccessible shortcut
    }
  }
  return shortcuts.slice(0, 6);
}

function listSystemRoots(trustedSet: Set<string>): HostDirectoryEntry[] {
  if (process.platform === 'win32') {
    const drives: HostDirectoryEntry[] = [];
    for (let code = 65; code <= 90; code++) {
      const letter = String.fromCharCode(code);
      const drivePath = `${letter}:\\`;
      try {
        if (fs.existsSync(drivePath) && fs.statSync(drivePath).isDirectory()) {
          drives.push({
            name: `${letter}: 盘`,
            fullPath: drivePath,
            isDrive: true,
            isTrusted: trustedSet.has(normalizePathForCompare(drivePath)),
          });
        }
      } catch {
        // skip unmounted or inaccessible drive
      }
    }
    return drives;
  }

  return [
    {
      name: '/',
      fullPath: '/',
      isDrive: true,
      isTrusted: trustedSet.has(normalizePathForCompare('/')),
    },
  ];
}

export function browseHostDirectories(rawPath?: string): HostDirectoryBrowseResult {
  const shortcuts = getHostShortcuts();
  const trustedSet = new Set(getTrustedWorkspaces().map(normalizePathForCompare));
  const trimmed = (rawPath ?? '').trim();

  if (!trimmed) {
    if (process.platform === 'win32') {
      return {
        currentPath: '',
        parentPath: null,
        isRootView: true,
        currentIsTrusted: false,
        shortcuts,
        entries: listSystemRoots(trustedSet),
      };
    }
    return browseHostDirectories(os.homedir());
  }

  const resolved = path.resolve(trimmed);
  if (!fs.existsSync(resolved)) {
    throw new Error(`目录不存在: ${resolved}`);
  }
  const stat = fs.statSync(resolved);
  if (!stat.isDirectory()) {
    throw new Error(`路径不是目录: ${resolved}`);
  }

  const parent = path.dirname(resolved);
  const isAtFsRoot = normalizePathForCompare(parent) === normalizePathForCompare(resolved);
  const parentPath = isAtFsRoot ? (process.platform === 'win32' ? '' : null) : parent;

  const entries: HostDirectoryEntry[] = [];
  let dirents: fs.Dirent[];
  try {
    dirents = fs.readdirSync(resolved, { withFileTypes: true });
  } catch (err: unknown) {
    throw new Error(`无权读取目录: ${(err as Error).message || resolved}`);
  }

  for (const dirent of dirents) {
    if (SYSTEM_HIDDEN_DIRS.has(dirent.name.toLowerCase())) continue;
    const fullPath = path.join(resolved, dirent.name);
    let isDir = dirent.isDirectory();
    if (!isDir && dirent.isSymbolicLink()) {
      try {
        isDir = fs.statSync(fullPath).isDirectory();
      } catch {
        isDir = false;
      }
    }
    if (!isDir) continue;
    entries.push({
      name: dirent.name,
      fullPath,
      isDrive: false,
      isTrusted: trustedSet.has(normalizePathForCompare(fullPath)),
    });
  }

  entries.sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }));

  return {
    currentPath: resolved,
    parentPath,
    isRootView: false,
    currentIsTrusted: trustedSet.has(normalizePathForCompare(resolved)),
    shortcuts,
    entries,
  };
}

export function createHostDirectory(parentPath: string, folderName: string): { path: string; name: string } {
  const cleanName = folderName.trim();
  if (!cleanName || cleanName === '.' || cleanName === '..') {
    throw new Error('文件夹名称不能为空');
  }
  if (/[<>:"/\\|?*\x00-\x1f]/.test(cleanName)) {
    throw new Error('文件夹名称包含非法字符');
  }

  const resolvedParent = path.resolve(parentPath.trim());
  if (!fs.existsSync(resolvedParent) || !fs.statSync(resolvedParent).isDirectory()) {
    throw new Error(`上级目录不存在: ${resolvedParent}`);
  }

  const target = path.join(resolvedParent, cleanName);
  if (fs.existsSync(target)) {
    throw new Error(`目录已存在: ${cleanName}`);
  }

  fs.mkdirSync(target);
  return { path: target, name: cleanName };
}

export function trustWorkspaceDirectory(rawPath: string): {
  ok: true;
  workspace: string;
  alreadyTrusted: boolean;
  workspaces: string[];
} {
  const trimmed = rawPath.trim();
  if (!trimmed) {
    throw new Error('工作区目录路径不能为空');
  }
  const resolved = path.resolve(trimmed);
  if (!fs.existsSync(resolved)) {
    throw new Error(`目录不存在: ${resolved}`);
  }
  if (!fs.statSync(resolved).isDirectory()) {
    throw new Error(`目标路径不是目录: ${resolved}`);
  }

  const settings = readSettings();
  const currentList = Array.isArray(settings.trustedWorkspaces)
    ? settings.trustedWorkspaces.filter((w): w is string => typeof w === 'string' && w.trim().length > 0)
    : [];

  const targetKey = normalizePathForCompare(resolved);
  const existingMatch = currentList.find((w) => normalizePathForCompare(w) === targetKey);
  const alreadyTrusted = Boolean(existingMatch);

  if (!alreadyTrusted) {
    updateSettings({
      trustedWorkspaces: [...currentList, resolved],
    });
  }

  return {
    ok: true,
    workspace: existingMatch ?? resolved,
    alreadyTrusted,
    workspaces: getTrustedWorkspaces(),
  };
}

export function resolveSafePath(workspace: string, relPath = ''): string {
  const base = path.resolve(workspace);
  const target = path.resolve(base, relPath || '.');
  const baseLower = base.toLowerCase();
  const targetLower = target.toLowerCase();
  if (targetLower !== baseLower && !targetLower.startsWith(baseLower + path.sep)) {
    throw new Error('Path traversal blocked');
  }
  return target;
}

export function listWorkspaceFiles(workspace: string, relPath = ''): FileEntry[] {
  const dir = resolveSafePath(workspace, relPath);
  if (!fs.existsSync(dir) || !fs.statSync(dir).isDirectory()) return [];

  const entries: FileEntry[] = [];
  for (const dirent of fs.readdirSync(dir, { withFileTypes: true })) {
    if (IGNORED_DIRS.has(dirent.name)) continue;
    const full = path.join(dir, dirent.name);
    let size = 0;
    let modifiedAt = '';
    try {
      const st = fs.statSync(full);
      size = st.size;
      modifiedAt = st.mtime.toISOString();
    } catch {
      continue;
    }
    const rel = relPath ? `${relPath.replace(/\\/g, '/')}/${dirent.name}` : dirent.name;
    entries.push({
      name: dirent.name,
      relativePath: rel,
      isDirectory: dirent.isDirectory(),
      size,
      modifiedAt,
    });
  }
  return entries.sort((a, b) => Number(b.isDirectory) - Number(a.isDirectory) || a.name.localeCompare(b.name));
}

export function searchWorkspaceFiles(workspace: string, query: string, maxResults = 40): FileEntry[] {
  const base = path.resolve(workspace);
  const q = query.trim().toLowerCase();
  const results: FileEntry[] = [];

  const walk = (dir: string, relBase: string, depth: number) => {
    if (depth > 5 || results.length >= maxResults) return;
    let items: fs.Dirent[];
    try {
      items = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const d of items) {
      if (results.length >= maxResults) return;
      if (IGNORED_DIRS.has(d.name)) continue;
      const rel = relBase ? `${relBase}/${d.name}` : d.name;
      if (!q || rel.toLowerCase().includes(q)) {
        const full = path.join(dir, d.name);
        try {
          const st = fs.statSync(full);
          results.push({
            name: d.name,
            relativePath: rel,
            isDirectory: d.isDirectory(),
            size: st.size,
            modifiedAt: st.mtime.toISOString(),
          });
        } catch {
          // ignore
        }
      }
      if (d.isDirectory()) {
        walk(path.join(dir, d.name), rel, depth + 1);
      }
    }
  };
  walk(base, '', 0);
  return results;
}

export function readWorkspaceFile(workspace: string, relPath: string): { path: string; content: string; truncated: boolean; size: number } {
  const target = resolveSafePath(workspace, relPath);
  const stat = fs.statSync(target);
  if (!stat.isFile()) throw new Error('Target is not a file');
  const maxBytes = 120_000;
  const fd = fs.openSync(target, 'r');
  try {
    const buf = Buffer.alloc(Math.min(stat.size, maxBytes));
    const readBytes = fs.readSync(fd, buf, 0, buf.length, 0);
    return {
      path: relPath,
      content: buf.subarray(0, readBytes).toString('utf8'),
      truncated: stat.size > maxBytes,
      size: stat.size,
    };
  } finally {
    fs.closeSync(fd);
  }
}

export async function getGitOverview(workspace: string): Promise<GitOverview> {
  const cwd = path.resolve(workspace);
  try {
    const { stdout: branchOut } = await execFileAsync('git', ['rev-parse', '--abbrev-ref', 'HEAD'], {
      cwd,
      timeout: 5000,
      windowsHide: true,
    });
    const { stdout: statusOut } = await execFileAsync('git', ['status', '--porcelain'], {
      cwd,
      timeout: 5000,
      windowsHide: true,
    });
    const { stdout: diffOut } = await execFileAsync('git', ['diff', '--stat=80', '-p', '--no-color'], {
      cwd,
      timeout: 8000,
      maxBuffer: 1024 * 1024,
      windowsHide: true,
    });

    const changes: GitChange[] = statusOut
      .split(/\r?\n/)
      .filter((l) => l.length >= 3)
      .map((l) => ({
        status: l.slice(0, 2).trim() || 'M',
        path: l.slice(3).trim(),
      }));

    return {
      isRepo: true,
      branch: branchOut.trim(),
      changes,
      diff: diffOut.slice(0, 80_000),
    };
  } catch {
    return { isRepo: false, branch: '', changes: [], diff: '' };
  }
}

export async function runQuickCommand(workspace: string, command: string): Promise<{ stdout: string; stderr: string; exitCode: number; durationMs: number }> {
  const cwd = path.resolve(workspace);
  const start = Date.now();
  try {
    const { stdout, stderr } = await execAsync(command, {
      cwd,
      timeout: 30_000,
      maxBuffer: 512 * 1024,
      windowsHide: true,
    });
    return {
      stdout: stdout.slice(0, 50_000),
      stderr: stderr.slice(0, 20_000),
      exitCode: 0,
      durationMs: Date.now() - start,
    };
  } catch (err: unknown) {
    const e = err as { stdout?: string; stderr?: string; code?: number; message?: string };
    return {
      stdout: String(e.stdout ?? '').slice(0, 50_000),
      stderr: String(e.stderr ?? e.message ?? 'Command failed').slice(0, 20_000),
      exitCode: typeof e.code === 'number' ? e.code : 1,
      durationMs: Date.now() - start,
    };
  }
}

export interface UploadedAttachment {
  id: string;
  name: string;
  mimeType: string;
  size: number;
  fullPath: string;
  relativePath: string;
  isImage: boolean;
}

const IMAGE_EXTENSIONS = new Set(['.png', '.jpg', '.jpeg', '.webp', '.gif', '.bmp', '.heic', '.heif']);

export function saveUploadedAttachment(options: {
  workspace?: string;
  fileName: string;
  mimeType?: string;
  dataBase64: string;
}): UploadedAttachment {
  const rawName = (options.fileName || 'attachment').trim();
  const safeBase = path.basename(rawName).replace(/[<>:"/\\|?*\x00-\x1f]/g, '_').slice(0, 120) || 'attachment';
  const cleanB64 = options.dataBase64.replace(/^data:[^;]+;base64,/, '').trim();
  if (!cleanB64) {
    throw new Error('附件内容为空');
  }
  const buffer = Buffer.from(cleanB64, 'base64');
  const maxBytes = 20 * 1024 * 1024;
  if (buffer.length > maxBytes) {
    throw new Error('单个附件不能超过 20 MB');
  }

  let baseDir = path.join(os.tmpdir(), 'antigravity-remote-uploads');
  let insideWorkspace = false;
  if (options.workspace && options.workspace.trim()) {
    const resolvedWs = path.resolve(options.workspace.trim());
    if (fs.existsSync(resolvedWs) && fs.statSync(resolvedWs).isDirectory()) {
      baseDir = path.join(resolvedWs, '.antigravity-uploads');
      insideWorkspace = true;
    }
  }

  fs.mkdirSync(baseDir, { recursive: true });
  const id = crypto.randomUUID().slice(0, 8);
  const storedName = `${Date.now()}-${id}-${safeBase}`;
  const fullPath = path.join(baseDir, storedName);
  fs.writeFileSync(fullPath, buffer);

  const ext = path.extname(safeBase).toLowerCase();
  const mimeType = (options.mimeType || 'application/octet-stream').trim();
  const isImage = mimeType.toLowerCase().startsWith('image/') || IMAGE_EXTENSIONS.has(ext);
  const relativePath = insideWorkspace ? `.antigravity-uploads/${storedName}` : fullPath;

  return {
    id,
    name: safeBase,
    mimeType,
    size: buffer.length,
    fullPath,
    relativePath,
    isImage,
  };
}
