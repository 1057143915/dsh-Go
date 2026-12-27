// Claude Code lists a fixed set of model slots (default/opus/sonnet/haiku/…), while a custom
// channel can list any number of models. The CLI's setModel accepts arbitrary custom model
// strings between turns (verified via Claude Agent SDK), so pass the real model id through and
// also record it per channel for the model gateway's upstream rewrite.
const selectedByChannel = new Map();

/** Logical model currently selected for this Claude channel (used by the model gateway). */
export function claudeSelectedModel(channelId) {
  return channelId ? selectedByChannel.get(channelId)?.current : undefined;
}

export async function wrapClaudeModelsCapability(modelsCap, channelModels, channelId) {
  const clean = [...new Set((channelModels ?? []).filter(m => typeof m === 'string' && m.trim()).map(m => m.trim()))];
  if (clean.length === 0 || !channelId || typeof modelsCap?.set !== 'function') {
    return modelsCap;
  }

  const currentAcp = modelsCap.current?.()?.model;
  let state = selectedByChannel.get(channelId);
  if (!state) {
    state = { current: clean.includes(currentAcp) ? currentAcp : clean[0] };
    selectedByChannel.set(channelId, state);
  }

  return {
    list: async () => clean.map(model => ({ id: model, label: model })),
    current: () => ({ model: state.current }),
    set: async ref => {
      const model = typeof ref?.model === 'string' ? ref.model : '';
      if (!clean.includes(model)) throw new Error(`Unsupported Claude custom model: ${model}`);
      // Set before calling the backend: it emits model.changed inside set(), and #receive reads current() then.
      const prev = state.current;
      state.current = model;
      try {
        const result = await modelsCap.set({ model, customModel: true });
        if (result?.kind === 'refused') throw new Error(result.reason || 'Claude refused the model switch');
        return result ?? { kind: 'switched' };
      } catch (error) {
        state.current = prev;
        throw error;
      }
    },
  };
}
