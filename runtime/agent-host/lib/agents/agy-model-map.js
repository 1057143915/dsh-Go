// agy ACP validates model IDs against a fixed built-in allowlist. Bridge exposes the channel's custom
// models to the UI and keeps one built-in ACP model slot as the transport pipe; the channel gateway
// rewrites outgoing requests to the currently selected custom model on this channel.
const selectedByChannel = new Map();

export function agySelectedModel(channelId) {
  return selectedByChannel.get(channelId)?.current ?? null;
}

export function wrapAgyModelsCapability(modelsCap, channelModels, channelId) {
  const clean = [...new Set((channelModels ?? []).filter(m => typeof m === 'string' && m.trim()).map(m => m.trim()))];
  if (clean.length === 0 || !channelId) return modelsCap;
  const currentAcp = modelsCap.current?.()?.model;
  const state = selectedByChannel.get(channelId) ?? { current: clean.includes(currentAcp) ? currentAcp : clean[0] };
  state.models = clean;
  selectedByChannel.set(channelId, state);
  return {
    list: async () => state.models.map(id => ({ id, label: id })),
    current: () => ({ model: state.current }),
    set: async (ref) => {
      const id = typeof ref?.model === 'string' ? ref.model : '';
      if (!state.models.includes(id)) throw new Error(`Unsupported agy custom model: ${id}`);
      const slotOptions = await modelsCap.list();
      const slot = slotOptions.find(o => typeof o?.id === 'string')?.id;
      if (!slot) throw new Error('agy ACP has no model slots available');
      // Set before calling the backend: it emits model.changed inside set(), and #receive reads current() then.
      const prev = state.current;
      state.current = id;
      try {
        const result = await modelsCap.set({ model: slot });
        if (result?.kind === 'refused') throw new Error(result.reason || 'agy refused model switch');
        return result ?? { kind: 'switched' };
      } catch (error) {
        state.current = prev;
        throw error;
      }
    },
  };
}
