import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {
  clearTranscriptCache,
  getConversationTranscriptPage,
  getTranscriptCacheStats,
  paginateMessages,
  type ChatMessageItem,
} from '../src/conversations.js';

function makeTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test('paginateMessages: never splits or skips multi-row steps sharing a stepIndex', () => {
  const rows: ChatMessageItem[] = [
    { id: 'c-0', stepIndex: 0, role: 'user', type: 'USER_INPUT', content: 'u0', status: 'DONE', createdAt: '' },
    { id: 'c-1', stepIndex: 1, role: 'assistant', type: 'AGENT_RESPONSE', content: 'a1', status: 'DONE', createdAt: '' },
    { id: 'c-1-tc-0', stepIndex: 1, role: 'tool', type: 'TOOL_CALL', content: 't1', status: 'DONE', createdAt: '' },
    { id: 'c-1-tc-1', stepIndex: 1, role: 'tool', type: 'TOOL_CALL', content: 't2', status: 'DONE', createdAt: '' },
    { id: 'c-1-tc-2', stepIndex: 1, role: 'tool', type: 'TOOL_CALL', content: 't3', status: 'DONE', createdAt: '' },
    { id: 'c-2', stepIndex: 2, role: 'user', type: 'USER_INPUT', content: 'u2', status: 'DONE', createdAt: '' },
    { id: 'c-3', stepIndex: 3, role: 'assistant', type: 'AGENT_RESPONSE', content: 'a3', status: 'DONE', createdAt: '' },
    { id: 'c-3-tc-0', stepIndex: 3, role: 'tool', type: 'TOOL_CALL', content: 't4', status: 'DONE', createdAt: '' },
  ];

  // Collect all pages backward with limit=2 (smaller than step 1's 4 rows!)
  const pages: ChatMessageItem[][] = [];
  let beforeStep: number | undefined;
  let guard = 0;
  while (guard++ < 10) {
    const page = paginateMessages(rows, { limit: 2, beforeStep });
    pages.unshift(page.messages);
    if (!page.hasMore) break;
    assert.notEqual(page.nextBeforeStep, null);
    beforeStep = page.nextBeforeStep!;
  }

  const flattened = pages.flat();
  assert.deepEqual(
    flattened.map((r) => r.id),
    rows.map((r) => r.id),
    'every row must appear exactly once in original order'
  );
  // Step 1 (4 rows) must stay intact in a single page
  assert.ok(pages.some((p) => p.filter((r) => r.stepIndex === 1).length === 4));
});

test('getConversationTranscriptPage: caches parsed transcript and invalidates on file change', async () => {
  const brain = makeTempDir('agy-transcript-cache-');
  clearTranscriptCache();
  try {
    const convId = 'conv_cache_test';
    const logDir = path.join(brain, convId, '.system_generated', 'logs');
    fs.mkdirSync(logDir, { recursive: true });
    const filePath = path.join(logDir, 'transcript.jsonl');

    const line0 = JSON.stringify({ step_index: 0, type: 'USER_INPUT', content: '<USER_REQUEST>hello</USER_REQUEST>' });
    const line1 = JSON.stringify({
      step_index: 1,
      type: 'AGENT_RESPONSE',
      content: 'working',
      tool_calls: [
        { name: 'read_file', arguments: '{}' },
        { name: 'run_command', arguments: '{}' },
      ],
    });
    fs.writeFileSync(filePath, `${line0}\n${line1}\n`, 'utf8');

    const p1 = await getConversationTranscriptPage(convId, { limit: 2, brainDir: brain });
    assert.equal(p1.messages.length, 3);
    assert.equal(p1.hasMore, true);
    assert.equal(p1.nextBeforeStep, 1);

    const statsAfterFirst = getTranscriptCacheStats();
    assert.equal(statsAfterFirst.misses, 1);
    assert.equal(statsAfterFirst.hits, 0);

    // Second page hits cache without re-reading/reparsing file
    const p2 = await getConversationTranscriptPage(convId, {
      limit: 2,
      beforeStep: p1.nextBeforeStep!,
      brainDir: brain,
    });
    assert.equal(p2.messages.length, 1);
    assert.equal(p2.messages[0].id, `${convId}-0`);
    assert.equal(p2.hasMore, false);

    const statsAfterSecond = getTranscriptCacheStats();
    assert.equal(statsAfterSecond.hits, 1);
    assert.equal(statsAfterSecond.misses, 1);

    // Append new step -> size & mtime change -> cache invalidates
    const line2 = JSON.stringify({ step_index: 2, type: 'AGENT_RESPONSE', content: 'done' });
    fs.appendFileSync(filePath, `${line2}\n`, 'utf8');

    const p3 = await getConversationTranscriptPage(convId, { limit: 1, brainDir: brain });
    assert.equal(p3.messages[0].content, 'done');
    const statsAfterUpdate = getTranscriptCacheStats();
    assert.equal(statsAfterUpdate.misses, 2);
  } finally {
    clearTranscriptCache();
    fs.rmSync(brain, { recursive: true, force: true });
  }
});
