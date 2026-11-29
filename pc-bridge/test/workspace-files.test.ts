import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {
  buildContentDisposition,
  decodeTextBuffer,
  detectFileDescriptor,
  isBufferLikelyBinary,
  parseByteRange,
} from '../src/file-types.js';
import { parseSkillFrontmatter } from '../src/config.js';
import { getGitOverview, inspectWorkspaceFile, listWorkspaceFiles, readWorkspaceFile } from '../src/workspace.js';

function makeTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test('detectFileDescriptor: classifies diverse file formats and binary samples accurately', () => {
  assert.equal(detectFileDescriptor('App.kt').category, 'code');
  assert.equal(detectFileDescriptor('README.md').category, 'markdown');
  assert.equal(detectFileDescriptor('data.json').category, 'json');
  assert.equal(detectFileDescriptor('report.csv').category, 'csv');
  assert.equal(detectFileDescriptor('index.html').category, 'html');
  assert.equal(detectFileDescriptor('logo.svg').category, 'svg');
  assert.equal(detectFileDescriptor('photo.webp').category, 'image');
  assert.equal(detectFileDescriptor('manual.pdf').category, 'pdf');
  assert.equal(detectFileDescriptor('song.mp3').category, 'audio');
  assert.equal(detectFileDescriptor('clip.mp4').category, 'video');
  assert.equal(detectFileDescriptor('spec.docx').category, 'office');
  assert.equal(detectFileDescriptor('sheet.xlsx').category, 'office');
  assert.equal(detectFileDescriptor('deck.pptx').category, 'office');
  assert.equal(detectFileDescriptor('bundle.tar.gz').category, 'archive');
  assert.equal(detectFileDescriptor('app-debug.apk').category, 'archive');
  assert.equal(detectFileDescriptor('cache.sqlite3').category, 'database');
  assert.equal(detectFileDescriptor('Dockerfile').category, 'code');

  // Sniffing extensionless files
  const textSample = Buffer.from('hello world\nline two\n', 'utf8');
  const binSample = Buffer.from([0x7f, 0x45, 0x4c, 0x46, 0x00, 0x01, 0x02, 0x03]);
  assert.equal(isBufferLikelyBinary(textSample), false);
  assert.equal(isBufferLikelyBinary(binSample), true);
  assert.equal(detectFileDescriptor('UNKNOWN_FILE', textSample).isBinary, false);
  assert.equal(detectFileDescriptor('UNKNOWN_FILE', binSample).isBinary, true);

  // SQLite magic header detection even without extension
  const sqliteHeader = Buffer.from('SQLite format 3\u0000moredata', 'ascii');
  assert.equal(detectFileDescriptor('store', sqliteHeader).category, 'database');
});

test('parseByteRange & buildContentDisposition: handles valid/invalid ranges and Unicode filenames', () => {
  assert.deepEqual(parseByteRange(undefined, 100), { kind: 'none' });
  assert.deepEqual(parseByteRange('bytes=0-9', 100), { kind: 'valid', start: 0, end: 9 });
  assert.deepEqual(parseByteRange('bytes=50-', 100), { kind: 'valid', start: 50, end: 99 });
  assert.deepEqual(parseByteRange('bytes=-20', 100), { kind: 'valid', start: 80, end: 99 });
  assert.deepEqual(parseByteRange('bytes=0-9999', 100), { kind: 'valid', start: 0, end: 99 });
  assert.deepEqual(parseByteRange('bytes=100-120', 100), { kind: 'invalid' });
  assert.deepEqual(parseByteRange('bytes=50-20', 100), { kind: 'invalid' });
  assert.deepEqual(parseByteRange('items=0-5', 100), { kind: 'invalid' });

  const header = buildContentDisposition('项目报告 (2026).pdf', 'attachment');
  assert.match(header, /^attachment; filename="[^"]+"; filename\*=UTF-8''/);
  assert.ok(header.includes(encodeURIComponent('项目报告 (2026).pdf').replace(/[()]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`)));
});

test('inspectWorkspaceFile, readWorkspaceFile & listWorkspaceFiles: metadata, binary protection, and includeIgnored', () => {
  const ws = makeTempDir('agy-files-test-');
  try {
    fs.writeFileSync(path.join(ws, 'hello.md'), '# Title\nHello', 'utf8');
    fs.writeFileSync(path.join(ws, 'img.png'), Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00]));
    fs.mkdirSync(path.join(ws, 'build'), { recursive: true });
    fs.writeFileSync(path.join(ws, 'build', 'app.apk'), Buffer.from([0x50, 0x4b, 0x03, 0x04, 0x00]));

    const defaultEntries = listWorkspaceFiles(ws, '');
    assert.equal(defaultEntries.some((e) => e.name === 'build'), false);
    const mdEntry = defaultEntries.find((e) => e.name === 'hello.md');
    assert.equal(mdEntry?.category, 'markdown');

    const allEntries = listWorkspaceFiles(ws, '', { includeIgnored: true });
    assert.equal(allEntries.some((e) => e.name === 'build'), true);

    const mdRead = readWorkspaceFile(ws, 'hello.md');
    assert.equal(mdRead.isBinary, false);
    assert.equal(mdRead.category, 'markdown');
    assert.equal(mdRead.content, '# Title\nHello');

    const pngRead = readWorkspaceFile(ws, 'img.png');
    assert.equal(pngRead.isBinary, true);
    assert.equal(pngRead.category, 'image');
    assert.equal(pngRead.content, '');

    const apkMeta = inspectWorkspaceFile(ws, 'build/app.apk');
    assert.equal(apkMeta.category, 'archive');
    assert.equal(apkMeta.mimeType, 'application/vnd.android.package-archive');
    assert.equal(apkMeta.size, 5);

    // Path traversal blocked
    assert.throws(() => inspectWorkspaceFile(ws, '../outside.txt'), /traversal/i);
    // Directory rejected
    assert.throws(() => inspectWorkspaceFile(ws, 'build'), /not a file/i);

    // Truncated multi-byte UTF-8 and UTF-16LE sequences do not emit U+FFFD replacement chars
    const utf8Bytes = Buffer.from('abc中文测试', 'utf8'); // '中' is 3 bytes (indices 3..5)
    assert.equal(decodeTextBuffer(utf8Bytes.subarray(0, 5), true), 'abc');
    assert.equal(decodeTextBuffer(utf8Bytes.subarray(0, 6), true), 'abc中');

    const utf16Le = Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from('Hello世界', 'utf16le')]);
    assert.equal(decodeTextBuffer(utf16Le.subarray(0, utf16Le.length - 1), true), 'Hello世');
  } finally {
    fs.rmSync(ws, { recursive: true, force: true });
  }
});

test('parseSkillFrontmatter: handles YAML folded/literal multiline blocks and quoted apostrophes', () => {
  const foldedDash = `---
name: agy-customizations
description: >-
  Comprehensive guide and reference for the Antigravity
  Customization System.
---
# Body`;
  assert.deepEqual(parseSkillFrontmatter(foldedDash), {
    name: 'agy-customizations',
    description: 'Comprehensive guide and reference for the Antigravity Customization System.',
  });

  const foldedPlain = `---
name: easyslides
description: >
  Use EasySlides to create, distill, edit, review, and export editable academic PPTX presentations.

  Integrates SVG-to-DrawingML pipeline.
---`;
  assert.deepEqual(parseSkillFrontmatter(foldedPlain), {
    name: 'easyslides',
    description:
      'Use EasySlides to create, distill, edit, review, and export editable academic PPTX presentations.\nIntegrates SVG-to-DrawingML pipeline.',
  });

  const literalBlock = `---
name: literal-skill
description: |-
  Line one
  Line two
---`;
  assert.deepEqual(parseSkillFrontmatter(literalBlock), {
    name: 'literal-skill',
    description: 'Line one\nLine two',
  });

  const apostropheInQuotes = `---
name: migrate-agent-settings
description: "Migrates the user's legacy settings and rules cleanly."
---`;
  assert.deepEqual(parseSkillFrontmatter(apostropheInQuotes), {
    name: 'migrate-agent-settings',
    description: "Migrates the user's legacy settings and rules cleanly.",
  });

  const unquotedApostrophe = `---
name: plain-skill
description: Migrates the user's settings without truncation
---`;
  assert.deepEqual(parseSkillFrontmatter(unquotedApostrophe), {
    name: 'plain-skill',
    description: "Migrates the user's settings without truncation",
  });
});

test('getGitOverview: returns recentCommits for the current git repository', async () => {
  const repoRoot = path.resolve(process.cwd(), '..');
  const overview = await getGitOverview(repoRoot);
  assert.equal(overview.isRepo, true);
  assert.ok(overview.branch.length > 0);
  assert.ok(Array.isArray(overview.recentCommits));
  assert.ok((overview.recentCommits?.length ?? 0) > 0);
  assert.ok(overview.recentCommits![0].hash.length >= 4);
  assert.ok(overview.recentCommits![0].subject.length > 0);
});
