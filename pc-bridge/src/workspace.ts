import { exec, execFile } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { PassThrough, Transform, type Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { promisify } from 'node:util';
import { readSettings, updateSettings } from './config.js';
import {
  decodeTextBuffer,
  detectFileDescriptor,
  type FileCategory,
} from './file-types.js';

const execFileAsync = promisify(execFile);
const execAsync = promisify(exec);

export interface WorkspaceDescriptor {
  id: string;
  name: string;
  path: string;
}

export interface FileEntry {
  name: string;
  relativePath: string;
  isDirectory: boolean;
  size: number;
  modifiedAt: string;
  mimeType?: string;
  extension?: string;
  category?: FileCategory;
}

export interface WorkspaceFileMeta {
  name: string;
  path: string;
  fullPath: string;
  size: number;
  modifiedAt: string;
  mimeType: string;
  extension: string;
  category: FileCategory;
  isBinary: boolean;
}

export interface WorkspaceFileReadResult {
  name: string;
  path: string;
  content: string;
  truncated: boolean;
  size: number;
  modifiedAt: string;
  mimeType: string;
  extension: string;
  category: FileCategory;
  isBinary: boolean;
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

export interface GitCommitSummary {
  hash: string;
  subject: string;
  relativeTime: string;
  author: string;
}

export interface GitOverview {
  isRepo: boolean;
  branch: string;
  changes: GitChange[];
  diff: string;
  diffTruncated?: boolean;
  diffError?: string;
  recentCommits?: GitCommitSummary[];
}

const IGNORED_DIRS = new Set([
  'node_modules',
  '.git',
  '.gradle',
  'build',
  'dist',
  '.idea',
  '__pycache__',
  '.next',
  'target',
]);
const SYSTEM_HIDDEN_DIRS = new Set([
  '$recycle.bin',
  'system volume information',
  'config.msi',
  'recovery',
  '$winreagent',
  'perflogs',
]);

const IS_CASE_INSENSITIVE_FS = process.platform === 'win32' || process.platform === 'darwin';
const MAX_UPLOAD_BYTES = 20 * 1024 * 1024;
const MAX_TOTAL_UPLOADS_BYTES = 200 * 1024 * 1024;
const ATTACHMENT_TTL_MS = 24 * 60 * 60 * 1000;
const MANAGED_UPLOADS_ROOT = path.join(os.homedir(), '.antigravity-remote', 'uploads');

export function normalizePathForCompare(p: string): string {
  const resolved = path.resolve(p).replace(/[\\/]+$/, '');
  return IS_CASE_INSENSITIVE_FS ? resolved.toLowerCase() : resolved;
}

export function isPathWithinRoot(rootPath: string, candidatePath: string): boolean {
  const normRoot = normalizePathForCompare(rootPath);
  const normCandidate = normalizePathForCompare(candidatePath);
  if (normCandidate === normRoot) return true;
  const sep = path.sep;
  const prefix = normRoot.endsWith(sep) ? normRoot : normRoot + sep;
  return normCandidate.startsWith(prefix);
}

function safeRealpath(targetPath: string): string {
  try {
    return fs.realpathSync(targetPath);
  } catch {
    return path.resolve(targetPath);
  }
}

export function computeWorkspaceId(workspacePath: string): string {
  const canonical = normalizePathForCompare(safeRealpath(workspacePath));
  return 'ws-' + crypto.createHash('sha256').update(canonical, 'utf8').digest('hex').slice(0, 12);
}

export function getTrustedWorkspaces(): string[] {
  const settings = readSettings();
  const list = Array.isArray(settings.trustedWorkspaces) ? settings.trustedWorkspaces : [];
  const existing = list.filter((p) => typeof p === 'string' && fs.existsSync(p));
  const cwd = process.cwd();
  if (!existing.some((p) => normalizePathForCompare(safeRealpath(p)) === normalizePathForCompare(safeRealpath(cwd)))) {
    existing.unshift(cwd);
  }
  return existing;
}

export function getTrustedWorkspaceDescriptors(): WorkspaceDescriptor[] {
  return getTrustedWorkspaces().map((wsPath) => {
    const resolved = path.resolve(wsPath);
    return {
      id: computeWorkspaceId(resolved),
      name: path.basename(resolved.replace(/[\\/]+$/, '')) || resolved,
      path: resolved,
    };
  });
}

/**
 * Resolves a workspace argument (either opaque workspace ID or path) strictly against
 * server-registered trusted workspaces. Rejects arbitrary unregistered paths.
 */
export function resolveTrustedWorkspace(
  workspaceOrId?: string,
  options: { fallbackToDefault?: boolean } = { fallbackToDefault: true }
): WorkspaceDescriptor {
  const descriptors = getTrustedWorkspaceDescriptors();
  const trimmed = (workspaceOrId ?? '').trim();

  if (!trimmed) {
    if (options.fallbackToDefault && descriptors.length > 0) {
      return descriptors[0];
    }
    throw new Error('未找到可用的受信任工作区');
  }

  const byId = descriptors.find((d) => d.id === trimmed);
  if (byId) return byId;

  const candidateKey = normalizePathForCompare(safeRealpath(trimmed));
  const byPath = descriptors.find((d) => normalizePathForCompare(safeRealpath(d.path)) === candidateKey);
  if (byPath) return byPath;

  throw new Error('工作区未在受信任列表中，请先在 PC 端或工作区管理中信任该目录');
}

function getHostShortcuts(): HostShortcut[] {
  const home = os.homedir();
  const candidates: HostShortcut[] = [
    { label: '用户目录', path: home },
    { label: '桌面', path: path.join(home, 'Desktop') },
    { label: '文档', path: path.join(home, 'Documents') },
    { label: '下载', path: path.join(home, 'Downloads') },
  ];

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
  const trustedSet = new Set(getTrustedWorkspaces().map((w) => normalizePathForCompare(safeRealpath(w))));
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
      isTrusted: trustedSet.has(normalizePathForCompare(safeRealpath(fullPath))),
    });
  }

  entries.sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }));

  return {
    currentPath: resolved,
    parentPath,
    isRootView: false,
    currentIsTrusted: trustedSet.has(normalizePathForCompare(safeRealpath(resolved))),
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
  workspaceId: string;
  alreadyTrusted: boolean;
  workspaces: string[];
  workspaceEntries: WorkspaceDescriptor[];
} {
  const trimmed = rawPath.trim();
  if (!trimmed) {
    throw new Error('工作区目录路径不能为空');
  }
  const resolved = safeRealpath(path.resolve(trimmed));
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
  const existingMatch = currentList.find((w) => normalizePathForCompare(safeRealpath(w)) === targetKey);
  const alreadyTrusted = Boolean(existingMatch);

  if (!alreadyTrusted) {
    updateSettings({
      trustedWorkspaces: [...currentList, resolved],
    });
  }

  const finalWorkspace = existingMatch ?? resolved;
  return {
    ok: true,
    workspace: finalWorkspace,
    workspaceId: computeWorkspaceId(finalWorkspace),
    alreadyTrusted,
    workspaces: getTrustedWorkspaces(),
    workspaceEntries: getTrustedWorkspaceDescriptors(),
  };
}

/**
 * Resolves a relative path within a workspace root using both lexical and canonical realpath
 * boundary checks so symlinks and Windows junctions cannot escape the workspace.
 */
export function resolveSafePath(workspace: string, relPath = ''): string {
  const baseLexical = path.resolve(workspace);
  if (!fs.existsSync(baseLexical)) {
    throw new Error('Workspace directory does not exist');
  }
  const baseReal = fs.realpathSync(baseLexical);
  const targetLexical = path.resolve(baseReal, relPath || '.');

  if (!isPathWithinRoot(baseReal, targetLexical)) {
    throw new Error('Path traversal blocked');
  }

  if (fs.existsSync(targetLexical)) {
    const targetReal = fs.realpathSync(targetLexical);
    if (!isPathWithinRoot(baseReal, targetReal)) {
      throw new Error('Symlink path traversal blocked');
    }
    return targetReal;
  }

  // Verify nearest existing ancestor is inside baseReal for non-existent paths
  let parent = path.dirname(targetLexical);
  while (parent && parent !== path.dirname(parent)) {
    if (fs.existsSync(parent)) {
      const parentReal = fs.realpathSync(parent);
      if (!isPathWithinRoot(baseReal, parentReal)) {
        throw new Error('Symlink ancestor traversal blocked');
      }
      break;
    }
    parent = path.dirname(parent);
  }

  return targetLexical;
}

export function listWorkspaceFiles(
  workspace: string,
  relPath = '',
  options: { includeIgnored?: boolean } = {}
): FileEntry[] {
  const baseReal = fs.realpathSync(path.resolve(workspace));
  const dir = resolveSafePath(baseReal, relPath);
  if (!fs.existsSync(dir) || !fs.statSync(dir).isDirectory()) return [];

  const entries: FileEntry[] = [];
  for (const dirent of fs.readdirSync(dir, { withFileTypes: true })) {
    if (!options.includeIgnored && IGNORED_DIRS.has(dirent.name)) continue;
    const full = path.join(dir, dirent.name);
    let size = 0;
    let modifiedAt = '';
    let isDirectory = dirent.isDirectory();
    try {
      const realEntry = fs.realpathSync(full);
      if (!isPathWithinRoot(baseReal, realEntry)) {
        continue; // hide symlinks/junctions pointing outside workspace
      }
      const st = fs.statSync(realEntry);
      isDirectory = st.isDirectory();
      size = st.size;
      modifiedAt = st.mtime.toISOString();
    } catch {
      continue;
    }
    const rel = relPath ? `${relPath.replace(/\\/g, '/')}/${dirent.name}` : dirent.name;
    const descriptor = isDirectory ? undefined : detectFileDescriptor(dirent.name);
    entries.push({
      name: dirent.name,
      relativePath: rel,
      isDirectory,
      size,
      modifiedAt,
      ...(descriptor
        ? {
            mimeType: descriptor.mimeType,
            extension: descriptor.extension,
            category: descriptor.category,
          }
        : {}),
    });
  }
  return entries.sort((a, b) => Number(b.isDirectory) - Number(a.isDirectory) || a.name.localeCompare(b.name));
}

function createAbortError(message = 'Operation aborted'): Error {
  const err = new Error(message);
  err.name = 'AbortError';
  return err;
}

export async function searchWorkspaceFiles(
  workspace: string,
  query: string,
  maxResults = 60,
  options: { includeIgnored?: boolean; maxVisitedEntries?: number; signal?: AbortSignal } = {}
): Promise<FileEntry[]> {
  if (options.signal?.aborted) {
    throw createAbortError('Workspace search aborted');
  }
  const baseReal = await fsp.realpath(path.resolve(workspace));
  const q = query.trim().toLowerCase();
  const results: FileEntry[] = [];
  const visitedDirs = new Set<string>([normalizePathForCompare(baseReal)]);
  const maxVisitedEntries = options.maxVisitedEntries ?? 10_000;
  let visitedEntries = 0;

  const walk = async (dir: string, relBase: string, depth: number): Promise<void> => {
    if (options.signal?.aborted) {
      throw createAbortError('Workspace search aborted');
    }
    if (depth > 6 || results.length >= maxResults || visitedEntries >= maxVisitedEntries) return;
    let dirHandle: fs.Dir;
    try {
      dirHandle = await fsp.opendir(dir);
    } catch {
      return;
    }
    try {
      for await (const d of dirHandle) {
        if (options.signal?.aborted) {
          throw createAbortError('Workspace search aborted');
        }
        if (results.length >= maxResults || visitedEntries >= maxVisitedEntries) break;
        if (!options.includeIgnored && IGNORED_DIRS.has(d.name)) continue;
        visitedEntries += 1;

        const full = path.join(dir, d.name);
        let realFull: string;
        let st: fs.Stats;
        try {
          realFull = await fsp.realpath(full);
          if (!isPathWithinRoot(baseReal, realFull)) continue;
          st = await fsp.stat(realFull);
        } catch {
          continue;
        }
        const rel = relBase ? `${relBase}/${d.name}` : d.name;
        if (!q || rel.toLowerCase().includes(q)) {
          const isDir = st.isDirectory();
          const descriptor = isDir ? undefined : detectFileDescriptor(d.name);
          results.push({
            name: d.name,
            relativePath: rel,
            isDirectory: isDir,
            size: st.size,
            modifiedAt: st.mtime.toISOString(),
            ...(descriptor
              ? {
                  mimeType: descriptor.mimeType,
                  extension: descriptor.extension,
                  category: descriptor.category,
                }
              : {}),
          });
        }
        if (st.isDirectory()) {
          const dirKey = normalizePathForCompare(realFull);
          if (!visitedDirs.has(dirKey)) {
            visitedDirs.add(dirKey);
            await walk(realFull, rel, depth + 1);
          }
        }
      }
    } finally {
      await dirHandle.close().catch(() => {});
    }
  };
  await walk(baseReal, '', 0);
  return results;
}

export interface OpenedWorkspaceFile {
  meta: WorkspaceFileMeta;
  handle: fsp.FileHandle;
}

export async function openWorkspaceFileForStreaming(
  workspace: string,
  relPath: string
): Promise<OpenedWorkspaceFile> {
  const cleanRel = relPath.trim();
  if (!cleanRel) throw new Error('File path is required');
  const resolvedWorkspace = path.resolve(workspace);
  const baseReal = await fsp.realpath(resolvedWorkspace);
  const target = resolveSafePath(baseReal, cleanRel);
  const realTarget = await fsp.realpath(target);
  if (!isPathWithinRoot(baseReal, realTarget)) {
    throw new Error('Symlink path traversal blocked');
  }
  const openFlags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW ?? 0);
  const handle = await fsp.open(realTarget, openFlags);
  try {
    const baseRealAfterOpen = await fsp.realpath(resolvedWorkspace);
    if (normalizePathForCompare(baseRealAfterOpen) !== normalizePathForCompare(baseReal)) {
      throw new Error('Workspace root changed during inspection');
    }

    const relFromBase = path.relative(baseReal, realTarget);
    if (!relFromBase || relFromBase === '.' || relFromBase.startsWith('..') || path.isAbsolute(relFromBase)) {
      throw new Error('Target is not a file inside workspace');
    }
    const segments = relFromBase.split(path.sep).filter(Boolean);
    let walkPath = baseReal;
    let pathStat: fs.BigIntStats | null = null;
    for (const seg of segments) {
      walkPath = path.join(walkPath, seg);
      const st = await fsp.lstat(walkPath, { bigint: true });
      if (st.isSymbolicLink()) {
        throw new Error('Symlink path component blocked');
      }
      pathStat = st;
    }
    if (!pathStat) {
      throw new Error('Target is not a file');
    }

    // On Linux, when /proc/self/fd exists, verify the open descriptor's kernel path BEFORE
    // sampling handle.stat() so any unlink before or between readlink and fstat is caught by
    // fdStat.nlink === 0n while valid filenames ending in " (deleted)" still pass.
    if (process.platform === 'linux') {
      let hasProcSelfFd = false;
      try {
        const procStat = await fsp.stat('/proc/self/fd');
        hasProcSelfFd = procStat.isDirectory();
      } catch {
        hasProcSelfFd = false;
      }
      if (hasProcSelfFd) {
        const fdTarget = await fsp.readlink(`/proc/self/fd/${handle.fd}`);
        if (!isPathWithinRoot(baseReal, fdTarget)) {
          throw new Error('Opened file descriptor escaped workspace root');
        }
      }
    }

    const fdStat = await handle.stat({ bigint: true });
    if (!fdStat.isFile() || !pathStat.isFile()) {
      throw new Error('Target is not a file');
    }
    if (fdStat.nlink === 0n) {
      throw new Error('Opened file was unlinked during inspection');
    }
    // Never skip identity verification when ino === 0n (e.g. FAT/virtual FS): verify dev, ino,
    // size, timestamps, and mode across the opened handle and canonical post-open lstat.
    if (
      fdStat.dev !== pathStat.dev ||
      fdStat.ino !== pathStat.ino ||
      fdStat.size !== pathStat.size ||
      fdStat.mtimeNs !== pathStat.mtimeNs ||
      fdStat.ctimeNs !== pathStat.ctimeNs ||
      (fdStat.ino === 0n && (fdStat.birthtimeNs !== pathStat.birthtimeNs || fdStat.mode !== pathStat.mode))
    ) {
      throw new Error('File changed during inspection');
    }

    const sizeNum = Number(fdStat.size);
    const sampleSize = Math.min(sizeNum, 8192);
    const sampleBuf = Buffer.alloc(sampleSize);
    const readRes = sampleSize > 0 ? await handle.read(sampleBuf, 0, sampleSize, 0) : { bytesRead: 0 };
    const name = path.basename(realTarget);
    const descriptor = detectFileDescriptor(name, sampleBuf.subarray(0, readRes.bytesRead));

    return {
      meta: {
        name,
        path: cleanRel.replace(/\\/g, '/'),
        fullPath: realTarget,
        size: sizeNum,
        modifiedAt: fdStat.mtime.toISOString(),
        mimeType: descriptor.mimeType,
        extension: descriptor.extension,
        category: descriptor.category,
        isBinary: descriptor.isBinary,
      },
      handle,
    };
  } catch (err) {
    await handle.close().catch(() => {});
    throw err;
  }
}

export function inspectWorkspaceFile(workspace: string, relPath: string): WorkspaceFileMeta {
  const cleanRel = relPath.trim();
  if (!cleanRel) throw new Error('File path is required');
  const baseReal = fs.realpathSync(path.resolve(workspace));
  const target = resolveSafePath(baseReal, cleanRel);
  const fd = fs.openSync(target, 'r');
  try {
    // Re-check canonical path after opening to reduce TOCTOU exposure
    const realAfterOpen = fs.realpathSync(target);
    if (!isPathWithinRoot(baseReal, realAfterOpen)) {
      throw new Error('Symlink path traversal blocked');
    }
    const stat = fs.fstatSync(fd);
    if (!stat.isFile()) throw new Error('Target is not a file');

    const sampleSize = Math.min(stat.size, 8192);
    const sampleBuf = Buffer.alloc(sampleSize);
    const readBytes = sampleSize > 0 ? fs.readSync(fd, sampleBuf, 0, sampleSize, 0) : 0;
    const name = path.basename(realAfterOpen);
    const descriptor = detectFileDescriptor(name, sampleBuf.subarray(0, readBytes));

    return {
      name,
      path: cleanRel.replace(/\\/g, '/'),
      fullPath: realAfterOpen,
      size: stat.size,
      modifiedAt: stat.mtime.toISOString(),
      mimeType: descriptor.mimeType,
      extension: descriptor.extension,
      category: descriptor.category,
      isBinary: descriptor.isBinary,
    };
  } finally {
    fs.closeSync(fd);
  }
}

export function readWorkspaceFile(
  workspace: string,
  relPath: string,
  options: { maxBytes?: number } = {}
): WorkspaceFileReadResult {
  const cleanRel = relPath.trim();
  if (!cleanRel) throw new Error('File path is required');
  const baseReal = fs.realpathSync(path.resolve(workspace));
  const target = resolveSafePath(baseReal, cleanRel);
  const fd = fs.openSync(target, 'r');
  try {
    // Re-check canonical path after opening to reduce TOCTOU exposure
    const realAfterOpen = fs.realpathSync(target);
    if (!isPathWithinRoot(baseReal, realAfterOpen)) {
      throw new Error('Symlink path traversal blocked');
    }
    const stat = fs.fstatSync(fd);
    if (!stat.isFile()) throw new Error('Target is not a file');

    const requestedMax = options.maxBytes ?? 256_000;
    const maxBytes = Math.max(4096, Math.min(requestedMax, 2 * 1024 * 1024));
    const sampleLen = Math.min(stat.size, 8192);
    const sampleBuf = Buffer.alloc(sampleLen);
    const sampleRead = sampleLen > 0 ? fs.readSync(fd, sampleBuf, 0, sampleLen, 0) : 0;
    const name = path.basename(realAfterOpen);
    const descriptor = detectFileDescriptor(name, sampleBuf.subarray(0, sampleRead));

    if (descriptor.isBinary) {
      return {
        name,
        path: cleanRel.replace(/\\/g, '/'),
        content: '',
        truncated: false,
        size: stat.size,
        modifiedAt: stat.mtime.toISOString(),
        mimeType: descriptor.mimeType,
        extension: descriptor.extension,
        category: descriptor.category,
        isBinary: true,
      };
    }

    const toRead = Math.min(stat.size, maxBytes);
    const buf = Buffer.alloc(toRead);
    const readBytes = toRead > 0 ? fs.readSync(fd, buf, 0, toRead, 0) : 0;
    const truncated = stat.size > maxBytes;
    return {
      name,
      path: cleanRel.replace(/\\/g, '/'),
      content: decodeTextBuffer(buf.subarray(0, readBytes), truncated),
      truncated,
      size: stat.size,
      modifiedAt: stat.mtime.toISOString(),
      mimeType: descriptor.mimeType,
      extension: descriptor.extension,
      category: descriptor.category,
      isBinary: false,
    };
  } finally {
    fs.closeSync(fd);
  }
}

export async function getGitOverview(workspace: string): Promise<GitOverview> {
  const cwd = fs.realpathSync(path.resolve(workspace));

  // Step 1: definitively determine whether this directory is a Git repository
  try {
    const { stdout: insideOut } = await execFileAsync('git', ['rev-parse', '--is-inside-work-tree'], {
      cwd,
      timeout: 4000,
      windowsHide: true,
    });
    if (insideOut.trim() !== 'true') {
      return { isRepo: false, branch: '', changes: [], diff: '' };
    }
  } catch {
    return { isRepo: false, branch: '', changes: [], diff: '' };
  }

  // Step 2: load branch, status, diff, and recent commits independently so partial timeouts/overflows don't flip isRepo
  const [branchRes, statusRes, diffRes, logRes] = await Promise.allSettled([
    execFileAsync('git', ['rev-parse', '--abbrev-ref', 'HEAD'], {
      cwd,
      timeout: 5000,
      windowsHide: true,
    }),
    execFileAsync('git', ['status', '--porcelain'], {
      cwd,
      timeout: 6000,
      maxBuffer: 1024 * 1024,
      windowsHide: true,
    }),
    execFileAsync('git', ['diff', '--stat=80', '-p', '--no-color'], {
      cwd,
      timeout: 8000,
      maxBuffer: 1024 * 1024,
      windowsHide: true,
    }),
    execFileAsync('git', ['log', '-n', '5', '--pretty=format:%h%x1f%s%x1f%cr%x1f%an'], {
      cwd,
      timeout: 5000,
      windowsHide: true,
    }),
  ]);

  const branch = branchRes.status === 'fulfilled' ? branchRes.value.stdout.trim() : 'HEAD';
  const changes: GitChange[] =
    statusRes.status === 'fulfilled'
      ? statusRes.value.stdout
          .split(/\r?\n/)
          .filter((l) => l.length >= 3)
          .map((l) => ({
            status: l.slice(0, 2).trim() || 'M',
            path: l.slice(3).trim(),
          }))
      : [];

  const recentCommits: GitCommitSummary[] =
    logRes.status === 'fulfilled'
      ? logRes.value.stdout
          .split(/\r?\n/)
          .map((line) => line.trim())
          .filter(Boolean)
          .map((line) => {
            const [hash = '', subject = '', relativeTime = '', author = ''] = line.split('\x1f');
            return { hash, subject, relativeTime, author };
          })
          .filter((c) => c.hash.length > 0)
      : [];

  let diff = '';
  let diffTruncated = false;
  let diffError: string | undefined;

  if (diffRes.status === 'fulfilled') {
    const rawDiff = diffRes.value.stdout;
    if (rawDiff.length > 80_000) {
      diff = rawDiff.slice(0, 80_000);
      diffTruncated = true;
    } else {
      diff = rawDiff;
    }
  } else {
    const err = diffRes.reason as { code?: string; killed?: boolean; stdout?: string; message?: string };
    if (typeof err?.stdout === 'string' && err.stdout.length > 0) {
      diff = err.stdout.slice(0, 80_000);
      diffTruncated = true;
    }
    if (err?.code === 'ERR_CHILD_PROCESS_STDIO_MAXBUFFER') {
      diffTruncated = true;
      diffError = 'Diff output exceeded buffer limit and was truncated.';
    } else if (err?.killed) {
      diffError = 'Diff computation timed out.';
    } else {
      diffError = err?.message || 'Failed to compute diff';
    }
  }

  return {
    isRepo: true,
    branch,
    changes,
    diff,
    recentCommits,
    ...(diffTruncated ? { diffTruncated } : {}),
    ...(diffError ? { diffError } : {}),
  };
}

export async function runQuickCommand(
  workspace: string,
  command: string
): Promise<{ stdout: string; stderr: string; exitCode: number; durationMs: number }> {
  const cwd = fs.realpathSync(path.resolve(workspace));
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

// ---------- Bridge-Managed Attachment Storage (Device + Workspace Scoped, TTL & Quota) ----------

export interface UploadedAttachment {
  id: string;
  name: string;
  mimeType: string;
  size: number;
  fullPath: string;
  relativePath: string;
  isImage: boolean;
  workspaceId?: string;
}

export interface ManagedAttachmentRecord extends UploadedAttachment {
  deviceId: string;
  workspaceId: string;
  createdAtMs: number;
  uploadDir: string;
}

const IMAGE_EXTENSIONS = new Set(['.png', '.jpg', '.jpeg', '.webp', '.gif', '.bmp', '.heic', '.heif']);

function sanitizeUploadFileName(rawName: string): string {
  const base = path.basename((rawName || 'attachment').trim());
  return base.replace(/[<>:"/\\|?*\x00-\x1f]/g, '_').slice(0, 120) || 'attachment';
}

function sanitizeSegment(raw: string, fallback: string): string {
  const clean = raw.replace(/[^a-zA-Z0-9_-]/g, '_').slice(0, 48);
  return clean || fallback;
}

interface PreexistingDiskFile {
  fullPath: string;
  size: number;
  mtimeMs: number;
}

function createUploadError(message: string, statusCode: number): Error & { statusCode: number } {
  const err = new Error(message) as Error & { statusCode: number };
  err.statusCode = statusCode;
  return err;
}

export class AttachmentStore {
  private readonly rootDir: string;
  private readonly stagingDir: string;
  private readonly records = new Map<string, ManagedAttachmentRecord>();
  private readonly preexistingFiles = new Map<string, PreexistingDiskFile>();
  private readonly maxFileBytes: number;
  private readonly maxTotalBytes: number;
  private readonly ttlMs: number;
  private inFlightBytes = 0;

  constructor(
    options: {
      rootDir?: string;
      maxFileBytes?: number;
      maxTotalBytes?: number;
      ttlMs?: number;
    } = {}
  ) {
    this.rootDir = options.rootDir ?? MANAGED_UPLOADS_ROOT;
    this.stagingDir = path.join(this.rootDir, '.staging');
    this.maxFileBytes = options.maxFileBytes ?? MAX_UPLOAD_BYTES;
    this.maxTotalBytes = options.maxTotalBytes ?? MAX_TOTAL_UPLOADS_BYTES;
    this.ttlMs = options.ttlMs ?? ATTACHMENT_TTL_MS;
    fs.mkdirSync(this.rootDir, { recursive: true });
    fs.mkdirSync(this.stagingDir, { recursive: true });
    this.reconcileFilesOnDisk();
  }

  public getRootDir(): string {
    return this.rootDir;
  }

  public getInFlightReservedBytes(): number {
    return this.inFlightBytes;
  }

  public getTrackedDiskBytes(): number {
    let total = 0;
    for (const r of this.records.values()) total += r.size;
    for (const p of this.preexistingFiles.values()) total += p.size;
    return total;
  }

  private getScopedDir(deviceId: string, workspaceId: string): string {
    const devSeg = sanitizeSegment(deviceId, 'device');
    const wsSeg = sanitizeSegment(workspaceId, 'default');
    const dir = path.join(this.rootDir, devSeg, wsSeg);
    fs.mkdirSync(dir, { recursive: true });
    return dir;
  }

  private evictOldestCommitted(excludeRecordId?: string): boolean {
    const candidates: Array<{
      kind: 'record' | 'preexisting';
      key: string;
      ts: number;
      fullPath: string;
    }> = [];

    for (const [id, rec] of this.records.entries()) {
      if (excludeRecordId && id === excludeRecordId) continue;
      candidates.push({
        kind: 'record',
        key: id,
        ts: rec.createdAtMs,
        fullPath: rec.fullPath,
      });
    }
    for (const [fullPath, entry] of this.preexistingFiles.entries()) {
      candidates.push({
        kind: 'preexisting',
        key: fullPath,
        ts: entry.mtimeMs,
        fullPath,
      });
    }

    candidates.sort((a, b) => a.ts - b.ts);

    for (const candidate of candidates) {
      let unlinked = false;
      try {
        fs.unlinkSync(candidate.fullPath);
        unlinked = true;
      } catch (err: unknown) {
        if ((err as NodeJS.ErrnoException)?.code === 'ENOENT') {
          unlinked = true;
        }
      }
      if (!unlinked) {
        continue;
      }
      if (candidate.kind === 'record') {
        this.records.delete(candidate.key);
      } else {
        this.preexistingFiles.delete(candidate.key);
      }
      return true;
    }

    return false;
  }

  private reserveCapacity(additionalBytes: number): void {
    this.cleanup();
    if (this.inFlightBytes + additionalBytes > this.maxTotalBytes) {
      throw createUploadError('附件上传总配额已满，请稍后重试', 413);
    }
    this.inFlightBytes += additionalBytes;
  }

  private releaseReservedCapacity(bytes: number): void {
    this.inFlightBytes = Math.max(0, this.inFlightBytes - bytes);
  }

  private createRecord(params: {
    deviceId: string;
    workspaceId: string;
    fileName: string;
    mimeType?: string;
    size: number;
    fullPath: string;
    uploadDir: string;
  }): ManagedAttachmentRecord {
    const id = `att-${crypto.randomBytes(8).toString('hex')}`;
    const ext = path.extname(params.fileName).toLowerCase();
    const mimeType = (params.mimeType || 'application/octet-stream').trim();
    const isImage = mimeType.toLowerCase().startsWith('image/') || IMAGE_EXTENSIONS.has(ext);
    const rec: ManagedAttachmentRecord = {
      id,
      name: params.fileName,
      mimeType,
      size: params.size,
      fullPath: params.fullPath,
      relativePath: path.relative(this.rootDir, params.fullPath).replace(/\\/g, '/'),
      isImage,
      deviceId: params.deviceId,
      workspaceId: params.workspaceId,
      createdAtMs: Date.now(),
      uploadDir: params.uploadDir,
    };
    this.records.set(id, rec);
    return rec;
  }

  public saveBase64(options: {
    deviceId: string;
    workspaceId: string;
    fileName: string;
    mimeType?: string;
    dataBase64: string;
  }): ManagedAttachmentRecord {
    this.cleanup();
    const safeBase = sanitizeUploadFileName(options.fileName);
    const cleanB64 = options.dataBase64.replace(/^data:[^;]+;base64,/, '').trim();
    if (!cleanB64) {
      throw createUploadError('附件内容为空', 400);
    }
    const approxBytes = Math.floor((cleanB64.length * 3) / 4);
    if (approxBytes > this.maxFileBytes + 1024) {
      throw createUploadError(`单个附件不能超过 ${Math.round(this.maxFileBytes / (1024 * 1024))} MB`, 413);
    }
    const buffer = Buffer.from(cleanB64, 'base64');
    if (buffer.length === 0) {
      throw createUploadError('附件内容为空', 400);
    }
    if (buffer.length > this.maxFileBytes) {
      throw createUploadError(`单个附件不能超过 ${Math.round(this.maxFileBytes / (1024 * 1024))} MB`, 413);
    }

    let reserved = 0;
    let fullPath: string | null = null;
    try {
      this.reserveCapacity(buffer.length);
      reserved = buffer.length;
      const uploadDir = this.getScopedDir(options.deviceId, options.workspaceId);
      const rand = crypto.randomBytes(4).toString('hex');
      const storedName = `${Date.now()}-${rand}-${safeBase}`;
      fullPath = path.join(uploadDir, storedName);
      fs.writeFileSync(fullPath, buffer);
      this.enforceDiskQuota(buffer.length, true);
      const rec = this.createRecord({
        deviceId: options.deviceId,
        workspaceId: options.workspaceId,
        fileName: safeBase,
        mimeType: options.mimeType,
        size: buffer.length,
        fullPath,
        uploadDir,
      });
      this.releaseReservedCapacity(reserved);
      reserved = 0;
      return rec;
    } catch (err) {
      if (fullPath) {
        try {
          if (fs.existsSync(fullPath)) fs.unlinkSync(fullPath);
        } catch {
          // ignore
        }
      }
      throw err;
    } finally {
      if (reserved > 0) {
        this.releaseReservedCapacity(reserved);
      }
    }
  }

  public async saveStream(options: {
    deviceId: string;
    workspaceId: string;
    fileName: string;
    mimeType?: string;
    stream: Readable;
    expectedBytes?: number;
  }): Promise<ManagedAttachmentRecord> {
    this.cleanup();
    const safeBase = sanitizeUploadFileName(options.fileName);
    const expected =
      typeof options.expectedBytes === 'number' && Number.isFinite(options.expectedBytes) && options.expectedBytes > 0
        ? Math.floor(options.expectedBytes)
        : 0;
    if (expected > this.maxFileBytes) {
      throw createUploadError(`单个附件不能超过 ${Math.round(this.maxFileBytes / (1024 * 1024))} MB`, 413);
    }

    let reservedForUpload = 0;
    let totalBytes = 0;
    let stagingPath: string | null = null;
    let fullPath: string | null = null;
    const inputRelay = new PassThrough();
    const ac = new AbortController();

    const onStreamAborted = () => {
      ac.abort(createUploadError('附件上传连接已中断', 400));
    };
    const onStreamClose = () => {
      if (!options.stream.readableEnded) {
        ac.abort(createUploadError('附件上传流提前关闭', 400));
      }
    };
    const onData = (chunk: Buffer | string) => {
      if (!inputRelay.destroyed && !inputRelay.write(chunk)) {
        options.stream.pause();
      }
    };
    const onDrain = () => {
      options.stream.resume();
    };
    const onEnd = () => {
      if (!inputRelay.destroyed) inputRelay.end();
    };
    const onInputError = (err: Error) => {
      if (!inputRelay.destroyed) inputRelay.destroy(err);
    };

    try {
      if (expected > 0) {
        this.reserveCapacity(expected);
        reservedForUpload = expected;
      }

      const uploadDir = this.getScopedDir(options.deviceId, options.workspaceId);
      fs.mkdirSync(this.stagingDir, { recursive: true });
      const rand = crypto.randomBytes(4).toString('hex');
      const storedName = `${Date.now()}-${rand}-${safeBase}`;
      fullPath = path.join(uploadDir, storedName);
      stagingPath = path.join(this.stagingDir, `${storedName}.part`);

      options.stream.once('aborted', onStreamAborted);
      options.stream.once('close', onStreamClose);
      options.stream.on('data', onData);
      options.stream.once('end', onEnd);
      options.stream.once('error', onInputError);
      inputRelay.on('drain', onDrain);

      const writeStream = fs.createWriteStream(stagingPath, { flags: 'wx' });
      const limiter = new Transform({
        transform: (chunk: Buffer | string, _encoding, callback) => {
          const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
          const nextTotal = totalBytes + buf.length;
          if (nextTotal > this.maxFileBytes) {
            callback(createUploadError(`单个附件不能超过 ${Math.round(this.maxFileBytes / (1024 * 1024))} MB`, 413));
            return;
          }
          if (nextTotal > reservedForUpload) {
            const needed = nextTotal - reservedForUpload;
            try {
              this.reserveCapacity(needed);
              reservedForUpload += needed;
            } catch (err) {
              callback(err as Error);
              return;
            }
          }
          totalBytes = nextTotal;
          callback(null, buf);
        },
      });

      await pipeline(inputRelay, limiter, writeStream, { signal: ac.signal });

      if (totalBytes === 0) {
        throw createUploadError('附件内容为空', 400);
      }

      this.enforceDiskQuota(totalBytes, true);
      fs.renameSync(stagingPath, fullPath);
      stagingPath = null;
      const rec = this.createRecord({
        deviceId: options.deviceId,
        workspaceId: options.workspaceId,
        fileName: safeBase,
        mimeType: options.mimeType,
        size: totalBytes,
        fullPath,
        uploadDir,
      });
      this.releaseReservedCapacity(reservedForUpload);
      reservedForUpload = 0;
      return rec;
    } catch (err) {
      if (stagingPath) {
        try {
          if (fs.existsSync(stagingPath)) fs.unlinkSync(stagingPath);
        } catch {
          // ignore cleanup failure
        }
      }
      if (fullPath) {
        try {
          if (fs.existsSync(fullPath)) fs.unlinkSync(fullPath);
        } catch {
          // ignore cleanup failure
        }
      }
      throw err;
    } finally {
      if (reservedForUpload > 0) {
        this.releaseReservedCapacity(reservedForUpload);
      }
      options.stream.off('aborted', onStreamAborted);
      options.stream.off('close', onStreamClose);
      options.stream.off('data', onData);
      options.stream.off('end', onEnd);
      options.stream.off('error', onInputError);
      inputRelay.off('drain', onDrain);
      if (!inputRelay.destroyed) {
        inputRelay.destroy();
      }
    }
  }

  /**
   * Resolves client-referenced attachment IDs strictly verifying ownership (deviceId) and workspace binding.
   */
  public resolveForRun(params: {
    deviceId: string;
    workspaceId: string;
    attachmentIds: string[];
  }): ManagedAttachmentRecord[] {
    this.cleanup();
    const resolved: ManagedAttachmentRecord[] = [];
    for (const id of params.attachmentIds) {
      const rec = this.records.get(id);
      if (!rec) {
        throw new Error(`附件不存在或已过期: ${id}`);
      }
      if (rec.deviceId !== params.deviceId) {
        throw new Error(`无权访问该附件: ${id}`);
      }
      if (rec.workspaceId !== params.workspaceId) {
        throw new Error(`附件与当前工作区不匹配: ${id}`);
      }
      if (!fs.existsSync(rec.fullPath) || !isPathWithinRoot(this.rootDir, safeRealpath(rec.fullPath))) {
        this.records.delete(id);
        throw new Error(`附件文件不可用: ${id}`);
      }
      resolved.push(rec);
    }
    return resolved;
  }

  public cleanup(): void {
    const now = Date.now();
    for (const [id, rec] of this.records.entries()) {
      if (now - rec.createdAtMs > this.ttlMs || !fs.existsSync(rec.fullPath)) {
        let removed = !fs.existsSync(rec.fullPath);
        if (!removed) {
          try {
            fs.unlinkSync(rec.fullPath);
            removed = true;
          } catch (err: unknown) {
            if ((err as NodeJS.ErrnoException)?.code === 'ENOENT') {
              removed = true;
            }
          }
        }
        if (removed) {
          this.records.delete(id);
        }
      }
    }
    for (const [fullPath, entry] of this.preexistingFiles.entries()) {
      if (now - entry.mtimeMs > this.ttlMs || !fs.existsSync(fullPath)) {
        let removed = !fs.existsSync(fullPath);
        if (!removed) {
          try {
            fs.unlinkSync(fullPath);
            removed = true;
          } catch (err: unknown) {
            if ((err as NodeJS.ErrnoException)?.code === 'ENOENT') {
              removed = true;
            }
          }
        }
        if (removed) {
          this.preexistingFiles.delete(fullPath);
        }
      }
    }
  }

  private enforceDiskQuota(requiredHeadroomBytes = 0, throwOnFailure = false): void {
    while (this.getTrackedDiskBytes() + requiredHeadroomBytes > this.maxTotalBytes) {
      if (!this.evictOldestCommitted()) {
        if (throwOnFailure) {
          throw createUploadError('附件上传总配额已满且无法清理旧文件，请稍后重试', 413);
        }
        break;
      }
    }
  }

  private reconcileFilesOnDisk(): void {
    const now = Date.now();
    const walk = (dir: string) => {
      let entries: fs.Dirent[];
      try {
        entries = fs.readdirSync(dir, { withFileTypes: true });
      } catch {
        return;
      }
      for (const entry of entries) {
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) {
          if (dir === this.rootDir && entry.name === '.staging') {
            try {
              fs.rmSync(full, { recursive: true, force: true });
              fs.mkdirSync(full, { recursive: true });
            } catch {
              // ignore staging cleanup failure
            }
            continue;
          }
          walk(full);
        } else if (entry.isFile()) {
          try {
            const st = fs.statSync(full);
            if (now - st.mtimeMs > this.ttlMs) {
              fs.unlinkSync(full);
            } else {
              this.preexistingFiles.set(full, {
                fullPath: full,
                size: st.size,
                mtimeMs: st.mtimeMs,
              });
            }
          } catch {
            // ignore
          }
        }
      }
    };
    walk(this.rootDir);
    this.enforceDiskQuota();
  }
}

let defaultAttachmentStoreInstance: AttachmentStore | null = null;

export function getDefaultAttachmentStore(): AttachmentStore {
  if (!defaultAttachmentStoreInstance) {
    defaultAttachmentStoreInstance = new AttachmentStore();
  }
  return defaultAttachmentStoreInstance;
}

export function toPublicAttachment(rec: ManagedAttachmentRecord): UploadedAttachment {
  return {
    id: rec.id,
    name: rec.name,
    mimeType: rec.mimeType,
    size: rec.size,
    fullPath: rec.fullPath,
    relativePath: rec.relativePath,
    isImage: rec.isImage,
    workspaceId: rec.workspaceId,
  };
}
