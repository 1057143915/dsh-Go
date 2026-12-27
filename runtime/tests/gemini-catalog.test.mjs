import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { channelHomeDir } from '../bridge/dsh-go-bridge/lib/agents/acp-env.js';
import { listGeminiCatalogSessions } from '../bridge/dsh-go-bridge/lib/agents/gemini-catalog.js';
import { normalizeCatalogRows } from '../bridge/dsh-go-bridge/lib/agents/catalog-filter.js';
import { nativeDeleteCatalogSession, supportsNativeSessionDelete } from '../bridge/dsh-go-bridge/lib/agents/native-session-delete.js';

function fixture() {
  const dataRoot = mkdtempSync(join(tmpdir(), 'gemini-cat-'));
  const homeDir = channelHomeDir(dataRoot, 'acp:gemini');
  const projectDir = join(homeDir, '.gemini', 'tmp', 'workspace');
  const chatsDir = join(projectDir, 'chats');
  mkdirSync(chatsDir, { recursive: true });
  writeFileSync(join(homeDir, '.gemini', 'settings.json'), '{"security":{}}');
  writeFileSync(join(projectDir, '.project_root'), '/root/workspace');
  const writeChat = (file, id, extra) => {
    const p = join(chatsDir, file);
    writeFileSync(p, [
      JSON.stringify({ sessionId: id, projectHash: 'h', startTime: '2026-12-26T17:55:00.000Z', lastUpdated: '2026-12-26T17:55:00.000Z', kind: 'main' }),
      JSON.stringify({ type: 'user', timestamp: '2026-12-26T17:55:01.000Z', content: [{ text: '<session_context>system preamble</session_context>' }] }),
      ...extra,
    ].join('\n') + '\n');
    return p;
  };
  return { dataRoot, projectDir, chatsDir, writeChat };
}

test('gemini native catalog lists real prompts, skips blank sessions, normalizes and deletes safely', async (t) => {
  const fx = fixture();
  t.after(() => rmSync(fx.dataRoot, { recursive: true, force: true }));
  const id1 = '11111111-2222-3333-4444-555555555555';
  const id2 = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee';
  const p1 = fx.writeChat('session-a.jsonl', id1, [
    JSON.stringify({ type: 'user', timestamp: '2026-12-26T17:56:00.000Z', content: [{ text: '第一条真实提问\n后面内容' }] }),
    JSON.stringify({ $set: { lastUpdated: '2026-12-26T17:57:00.000Z' } }),
  ]);
  const p2 = fx.writeChat('session-b.jsonl', id2, [
    JSON.stringify({ type: 'user', timestamp: '2026-12-26T17:58:00.000Z', content: [{ text: '较早的旧对话' }] }),
  ]);
  const blank = fx.writeChat('session-blank.jsonl', '99999999-0000-1111-2222-333333333333', []);

  assert.equal(supportsNativeSessionDelete('acp:gemini'), true);
  const raw = await listGeminiCatalogSessions(fx.dataRoot);
  assert.deepEqual(raw.map(r => r.id), [id2, id1]);
  assert.equal(raw[1].title.text, '第一条真实提问');
  assert.equal(raw[1].cwd, '/root/workspace');
  assert.equal(raw[1].updatedAt, Date.parse('2026-12-26T17:57:00.000Z'));

  const normalized = await normalizeCatalogRows(raw, { backendId: 'acp:gemini', cwd: '/root/workspace' });
  assert.equal(normalized[0].title, '较早的旧对话');
  assert.equal(normalized[1].title, '第一条真实提问');

  await assert.rejects(() => nativeDeleteCatalogSession('acp:gemini', '../escape', { dataRoot: fx.dataRoot }), /invalid sessionId/);
  assert.equal(existsSync(p1), true);

  await nativeDeleteCatalogSession('acp:gemini', id2, { dataRoot: fx.dataRoot });
  assert.equal(existsSync(p2), false);
  assert.equal(existsSync(p1), true);
  assert.equal(existsSync(blank), true);

  const after = await listGeminiCatalogSessions(fx.dataRoot);
  assert.deepEqual(after.map(r => r.id), [id1]);
});
