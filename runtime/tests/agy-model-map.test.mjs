import assert from 'node:assert/strict';
import { test } from 'node:test';
import { agySelectedModel, wrapAgyModelsCapability } from '../bridge/dsh-go-bridge/lib/agents/agy-model-map.js';

function fakeAcpModels(slotIds = ['gemini-4-neon', 'gemini-4-carbon']) {
  let cur = slotIds[0];
  const calls = [];
  return {
    calls,
    list: async () => slotIds.map(id => ({ id, label: id })),
    current: () => ({ model: cur }),
    set: async (ref) => {
      if (!slotIds.includes(ref.model)) throw new Error(`Unknown model ID: ${ref.model}`);
      calls.push(ref.model);
      cur = ref.model;
      return { kind: 'switched' };
    },
  };
}

test('1 and 2 custom models list fully and pipe through one official slot', async () => {
  for (const models of [['m-one'], ['m-one', 'm-two']]) {
    const acp = fakeAcpModels();
    const wrapped = wrapAgyModelsCapability(acp, models, 'ch-small-' + models.length);
    assert.deepEqual(await wrapped.list(), models.map(id => ({ id, label: id })));
    assert.equal(wrapped.current().model, models[0]);
    assert.equal(agySelectedModel('ch-small-' + models.length), models[0]);
    if (models.length === 2) {
      await wrapped.set({ model: 'm-two' });
      assert.equal(wrapped.current().model, 'm-two');
      assert.equal(agySelectedModel('ch-small-2'), 'm-two');
      assert.deepEqual(acp.calls, ['gemini-4-neon']);
    }
  }
});

test('20 custom models all listed, switching updates current and gateway target', async () => {
  const models = Array.from({ length: 20 }, (_, i) => `vendor/model-${i + 1}`);
  const acp = fakeAcpModels();
  const cid = 'ch-twenty';
  const wrapped = wrapAgyModelsCapability(acp, models, cid);
  const listed = await wrapped.list();
  assert.equal(listed.length, 20);
  await wrapped.set({ model: 'vendor/model-17' });
  assert.equal(wrapped.current().model, 'vendor/model-17');
  assert.equal(agySelectedModel(cid), 'vendor/model-17');
  assert.deepEqual(acp.calls, ['gemini-4-neon']);

  await assert.rejects(() => wrapped.set({ model: 'not-in-channel' }), /Unsupported agy custom model/);
  assert.equal(wrapped.current().model, 'vendor/model-17');
});

test('empty channel models leaves capability untouched', () => {
  const acp = fakeAcpModels();
  assert.equal(wrapAgyModelsCapability(acp, [], 'ch-empty'), acp);
});

test('refused ACP set does not update selected custom model', async () => {
  const models = ['m-a', 'm-b'];
  const acp = fakeAcpModels();
  acp.set = async () => ({ kind: 'refused', reason: 'denied by agy' });
  const wrapped = wrapAgyModelsCapability(acp, models, 'ch-refused');
  await assert.rejects(() => wrapped.set({ model: 'm-b' }), /denied by agy/);
  assert.equal(wrapped.current().model, 'm-a');
  assert.equal(agySelectedModel('ch-refused'), 'm-a');
});
