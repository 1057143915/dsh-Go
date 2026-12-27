import assert from 'node:assert/strict';
import { test } from 'node:test';
import { claudeSelectedModel, wrapClaudeModelsCapability } from '../bridge/dsh-go-bridge/lib/agents/claude-model-map.js';

function fakeCap(initial = 'slot-default') {
  const calls = [];
  let cur = initial;
  return {
    calls,
    list: async () => [{ id: 'slot-default', label: 'm0' }, { id: 'opus', label: 'm1' }],
    current: () => ({ model: cur }),
    set: async ref => {
      calls.push(ref);
      cur = ref.model;
      return { kind: 'switched' };
    },
  };
}

test('lists all channel models even with nine models and passes custom model id directly to setModel', async () => {
  const models = Array.from({ length: 9 }, (_, i) => `prov/model-${i}`);
  const cap = fakeCap();
  const w = await wrapClaudeModelsCapability(cap, models, 'ch9');
  const listed = await w.list();
  assert.equal(listed.length, 9);
  assert.deepEqual(listed.map(x => x.id), models);

  await w.set({ model: 'prov/model-7' });
  assert.deepEqual(cap.calls.at(-1), { model: 'prov/model-7', customModel: true });
  assert.equal(w.current().model, 'prov/model-7');
  assert.equal(claudeSelectedModel('ch9'), 'prov/model-7');

  // Switching again to a 9th model goes straight through without borrowing slots
  await w.set({ model: 'prov/model-8' });
  assert.equal(cap.calls.at(-1).model, 'prov/model-8');
  assert.equal(cap.calls.at(-1).customModel, true);
});

test('rejects model outside channel list and rolls back on refused or throw', async () => {
  const cap = fakeCap();
  const w = await wrapClaudeModelsCapability(cap, ['m-a', 'm-b'], 'ch-rollback');
  await assert.rejects(() => w.set({ model: 'm-x' }), /Unsupported Claude custom model/);
  const prev = w.current().model;
  cap.set = async () => ({ kind: 'refused', reason: 'nope' });
  await assert.rejects(() => w.set({ model: 'm-b' }), /nope/);
  assert.equal(w.current().model, prev);
  cap.set = async () => { throw new Error('boom'); };
  await assert.rejects(() => w.set({ model: 'm-b' }), /boom/);
  assert.equal(w.current().model, prev);
});

test('degenerate inputs pass through unchanged and channel state is per wrapper update', async () => {
  const cap = fakeCap();
  assert.equal(await wrapClaudeModelsCapability(cap, [], 'ch-e'), cap);
  assert.equal(await wrapClaudeModelsCapability(cap, ['a'], ''), cap);
});
