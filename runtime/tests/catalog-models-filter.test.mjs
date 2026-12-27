import assert from 'node:assert/strict';
import { test } from 'node:test';
import { wrapGeminiModelsCapability, wrapOpencodeModelsCapability } from '../bridge/dsh-go-bridge/lib/agents/catalog-models-filter.js';

test('Gemini list exposes all channel model ids and set forwards custom id directly', async () => {
  const calls = [];
  const modelsCap = {
    list: async () => [{ id: 'auto', label: 'Auto' }, { id: 'gemini-2.5-pro', label: 'gemini-2.5-pro' }],
    current: () => ({ model: 'workbuddy/deepseek-v4.1-flash' }),
    set: async ref => { calls.push(ref.model); return {}; },
  };
  const custom = ['workbuddy/deepseek-v4.1-flash', 'workbuddy/kimi-k3.2-flash'];
  const w = wrapGeminiModelsCapability(modelsCap, custom);
  assert.deepEqual(await w.list(), custom.map(id => ({ id, label: id })));
  assert.equal(w.current().model, 'workbuddy/deepseek-v4.1-flash');
  await w.set({ model: 'workbuddy/kimi-k3.2-flash' });
  assert.deepEqual(calls, ['workbuddy/kimi-k3.2-flash']);
  assert.equal(wrapGeminiModelsCapability(modelsCap, []), modelsCap);
});

test('OpenCode list drops built-in opencode/* models and strips Custom/ prefix on labels only', async () => {
  const calls = [];
  const opts = [
    ...Array.from({ length: 9 }, (_, i) => ({ id: `opencode/free-${i}`, label: `OpenCode/Free ${i}` })),
    { id: 'dsh-go-123/workbuddy/kimi', label: 'Custom/workbuddy/kimi' },
    { id: 'dsh-go-999/other', label: 'Custom/other' },
  ];
  const modelsCap = {
    list: async () => opts,
    current: () => ({ model: 'dsh-go-123/workbuddy/kimi' }),
    set: async ref => { calls.push(ref.model); return { kind: 'switched' }; },
  };
  const w = wrapOpencodeModelsCapability(modelsCap, 'dsh-go-123');
  assert.deepEqual(await w.list(), [{ id: 'dsh-go-123/workbuddy/kimi', label: 'workbuddy/kimi' }]);
  assert.equal(w.current().model, 'dsh-go-123/workbuddy/kimi');
  await w.set({ model: 'dsh-go-123/workbuddy/kimi' });
  assert.deepEqual(calls, ['dsh-go-123/workbuddy/kimi']);
});
