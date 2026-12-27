import assert from 'node:assert/strict';
import { existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { wrapClaudeModelsCapability } from '../bridge/dsh-go-bridge/lib/agents/claude-model-map.js';
import { wrapAgyModelsCapability } from '../bridge/dsh-go-bridge/lib/agents/agy-model-map.js';
import { cleanGeminiHistory } from '../bridge/dsh-go-bridge/lib/agents/hub.js';
import { channelHomeDir, syncAcpChannelFiles } from '../bridge/dsh-go-bridge/lib/agents/acp-env.js';
import { geminiTmpRoots } from '../bridge/dsh-go-bridge/lib/agents/gemini-catalog.js';

test('Claude logical models exclude non-channel display labels and update current before backend emits', async () => {
  let cap;
  let observedDuringSet;
  const modelsCap = {
    current: () => ({ model: 'default' }),
    list: async () => [
      { id: 'default', label: 'm1' },
      { id: 'sonnet', label: 'm1' },
      { id: 'opus', label: 'Default (recommended)' }, // no modelTruth: displayName, not a model
      { id: 'haiku', label: 'm2' },
    ],
    set: async ({ model }) => {
      observedDuringSet = cap.current().model;
      return { kind: 'switched', via: model };
    },
  };
  cap = await wrapClaudeModelsCapability(modelsCap, ['m1', 'm2'], 'ch-audit-labels');
  assert.deepEqual((await cap.list()).map(o => o.id), ['m1', 'm2']);
  assert.equal(cap.current().model, 'm1');
  const r = await cap.set({ model: 'm2' });
  assert.equal(r.kind, 'switched');
  assert.equal(observedDuringSet, 'm2');
  assert.equal(cap.current().model, 'm2');

  // refused / throwing switch rolls state back
  modelsCap.set = async () => ({ kind: 'refused', reason: 'no' });
  await assert.rejects(cap.set({ model: 'm1' }), /no/);
  assert.equal(cap.current().model, 'm2');
});

test('agy wrapper updates current before backend emits and rolls back on failure', async () => {
  let cap;
  let observedDuringSet;
  const modelsCap = {
    current: () => ({ model: 'slot1' }),
    list: async () => [{ id: 'slot1' }],
    set: async () => { observedDuringSet = cap.current().model; return { kind: 'switched' }; },
  };
  cap = wrapAgyModelsCapability(modelsCap, ['m1', 'm2'], 'audit-test-channel');
  await cap.set({ model: 'm2' });
  assert.equal(observedDuringSet, 'm2');
  modelsCap.set = async () => { throw new Error('boom'); };
  await assert.rejects(cap.set({ model: 'm1' }), /boom/);
  assert.equal(cap.current().model, 'm2');
});

test('cleanGeminiHistory strips only leading injected context and preserves image-only user messages', () => {
  const events = [
    { type: 'user.message', text: '讨论 <session_context>这个标签</session_context> 的写法', blocks: [{ type: 'text', text: '讨论 <session_context>这个标签</session_context> 的写法' }] },
    { type: 'user.message', text: '<session_context>目录树</session_context>\n你好', blocks: [{ type: 'text', text: '<session_context>目录树</session_context>\n你好' }] },
    { type: 'user.message', text: '<session_context>上下文</session_context>', blocks: [{ type: 'text', text: '<session_context>上下文</session_context>' }, { type: 'image', path: '/a.png' }] },
    { type: 'user.message', text: '[Function Response: google_web_search]', blocks: [{ type: 'text', text: '[Function Response: google_web_search]' }] },
  ];
  const cleaned = cleanGeminiHistory(events);
  assert.equal(cleaned.length, 3);
  assert.equal(cleaned[0].text, '讨论 <session_context>这个标签</session_context> 的写法');
  assert.equal(cleaned[1].text, '你好');
  assert.equal(cleaned[2].blocks.length, 1);
  assert.equal(cleaned[2].blocks[0].type, 'image');
});

test('unbinding Gemini channel keeps local session files and switches catalog root to official home', () => {
  const dataRoot = mkdtempSync(join(tmpdir(), 'dsh-gem-home-test-'));
  try {
    const homeDir = channelHomeDir(dataRoot, 'acp:gemini');
    const chatDir = join(homeDir, '.gemini', 'tmp', 'proj', 'chats');
    mkdirSync(chatDir, { recursive: true });
    writeFileSync(join(chatDir, 'session-abc.jsonl'), '{"sessionId":"abc"}\n');
    const settings = join(homeDir, '.gemini', 'settings.json');
    writeFileSync(settings, '{"security":{}}');

    assert.deepEqual(geminiTmpRoots(dataRoot), [join(homeDir, '.gemini', 'tmp')]);
    syncAcpChannelFiles(dataRoot, 'acp:gemini', null);
    assert.equal(existsSync(settings), false, 'channel settings.json should be removed');
    assert.equal(existsSync(join(chatDir, 'session-abc.jsonl')), true, 'local chat history must survive unbind');
    const roots = geminiTmpRoots(dataRoot);
    assert.equal(roots.length, 1);
    assert.notEqual(roots[0], join(homeDir, '.gemini', 'tmp'));
    assert.ok(roots[0].endsWith('/.gemini/tmp'));
  } finally {
    rmSync(dataRoot, { recursive: true, force: true });
  }
});
