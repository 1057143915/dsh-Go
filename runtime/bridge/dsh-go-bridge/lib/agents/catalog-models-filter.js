// Pure model-list wrappers for ACP backends whose channel is a custom provider with its own model IDs.
export function wrapGeminiModelsCapability(modelsCap, channelModels) {
  const clean = [...new Set((channelModels ?? []).filter(m => typeof m === 'string' && m.trim()).map(m => m.trim()))];
  if (clean.length === 0) return modelsCap;
  return {
    list: async () => clean.map(id => ({ id, label: id })),
    current: () => modelsCap.current(),
    set: (ref) => modelsCap.set(ref),
  };
}

export function wrapOpencodeModelsCapability(modelsCap, providerId) {
  const prefix = `${providerId}/`;
  return {
    list: async () => {
      const options = await modelsCap.list();
      return options
        .filter(option => typeof option?.id === 'string' && option.id.startsWith(prefix))
        .map(option => ({ id: option.id, label: String(option.label ?? option.id).replace(/^Custom\//, '') }));
    },
    current: () => modelsCap.current(),
    set: (ref) => modelsCap.set(ref),
  };
}
