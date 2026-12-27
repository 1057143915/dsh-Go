// Regression: opening a Codex session on a custom channel must not read an
// out-of-scope `launch` inside openCodexSession; custom model list and effort
// fallbacks are wired through prepareCodexRuntime -> deps.customChannel.
import assert from 'node:assert/strict';
import { chmodSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';

const vendor = await import('../bridge/dsh-go-bridge/lib/vendor/agent-backends/agent-backends.mjs');

const FAKE_SERVER = `#!/usr/bin/env node
const readline = require('node:readline');
const rl = readline.createInterface({ input: process.stdin });
const cwd = process.cwd();
rl.on('line', line => {
  let msg;
  try { msg = JSON.parse(line); } catch { return; }
  if (msg.id === undefined) return;
  const reply = result => process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: msg.id, result }) + '\\n');
  if (msg.method === 'initialize') return reply({ userAgent: 'fake-codex', codexHome: process.env.CODEX_HOME || '' });
  if (msg.method === 'config/read') return reply({ config: {} });
  if (msg.method === 'thread/start') return reply({
    thread: { id: 'thr_custom_1', cwd, status: { type: 'idle' } },
    cwd,
    model: 'relay-model-a',
    modelProvider: 'dshtui-relay',
    reasoningEffort: 'medium',
  });
  if (msg.method === 'model/list') return reply({ data: [{ model: 'official-only', hidden: false, supportedReasoningEfforts: [] }] });
  if (msg.method === 'collaborationMode/list') return reply({ data: [] });
  reply({});
});
`;

test('custom-channel Codex session opens with channel models and fallback effort levels', async (t) => {
  if (process.platform === 'win32') return t.skip('posix shell fixture');
  const root = mkdtempSync(join(tmpdir(), 'codex-custom-open-'));
  const prevHome = process.env.CODEX_HOME;
  process.env.CODEX_HOME = join(root, 'codex-home');
  mkdirSync(process.env.CODEX_HOME, { recursive: true });
  const bin = join(root, 'codex');
  writeFileSync(bin, FAKE_SERVER, { mode: 0o755 });
  chmodSync(bin, 0o755);

  const dataDir = join(root, 'agent-data');
  const store = vendor.fileCodexChannels(dataDir);
  store.save({ id: 'relay', name: 'Relay', baseUrl: 'http://127.0.0.1:9/v1', models: { 'relay-model-a': 'relay-model-a', 'relay-model-b': 'relay-model-b' } });
  store.setActive('relay');

  let session;
  t.after(async () => {
    if (session) await session.dispose().catch(() => {});
    await vendor.closeAllCodexHubs().catch(() => {});
    if (prevHome === undefined) delete process.env.CODEX_HOME;
    else process.env.CODEX_HOME = prevHome;
    rmSync(root, { recursive: true, force: true });
  });

  session = await vendor.codexBackend.open(
    { kind: 'create', cwd: root },
    { cwd: root, dataDir, debug: () => {}, locale: () => 'zh' },
    { executable: { path: bin, version: '0.180.0' } },
  );
  assert.equal(session.status === 'disposed', false);
  const models = await session.capabilities.models.list();
  assert.deepEqual(models.map(m => m.id).sort(), ['relay-model-a', 'relay-model-b']);
  assert.deepEqual(session.capabilities.effort.levels().map(l => l.id), ['low', 'medium', 'high']);
});
