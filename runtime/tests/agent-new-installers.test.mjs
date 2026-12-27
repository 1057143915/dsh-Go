import assert from 'node:assert/strict';
import { test } from 'node:test';
import { installationOf } from '../bridge/dsh-go-bridge/lib/agents/agent-install.js';

test('installationOf offers npm-global installers for Gemini, Qwen and OpenCode at pinned versions', () => {
  const cases = [
    ['acp:gemini', '@google/gemini-cli', '0.74.1'],
    ['acp:qwen', '@qwen-code/qwen-code', '0.32.0'],
    ['acp:opencode', 'opencode-ai', '1.19.6'],
  ];
  for (const [id, name, ver] of cases) {
    const spec = installationOf(id, {});
    assert.equal(spec.kind, 'npm-global');
    assert.equal(spec.version, ver);
    assert.deepEqual(spec.packages, [{ name, version: ver }]);
  }
});

test('Pi and Codex installers target the updated current versions', () => {
  assert.equal(installationOf('acp:pi', {}).version, '1.12.0');
  assert.deepEqual(installationOf('acp:pi', {}).packages.map(p => `${p.name}@${p.version}`), [
    '@earendil-works/pi-coding-agent@1.12.0',
    'pi-acp@0.0.36',
  ]);
  assert.equal(installationOf('codex', {}).version, '0.180.0');
  assert.equal(installationOf('unknown-backend', {}), undefined);
});
