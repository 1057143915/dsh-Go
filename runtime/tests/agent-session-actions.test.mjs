import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { test } from 'node:test';
import { createAgentCommands, runAgentCommand } from '../bridge/dsh-go-bridge/lib/agents/commands.js';
import { createAgentRoutes } from '../bridge/dsh-go-bridge/lib/agents/routes.js';
import { AgentError } from '../bridge/dsh-go-bridge/lib/agents/hub.js';

function fakeHub() {
  const calls = [];
  return {
    calls,
    sessions: async () => [{ id: 's1', title: 't', cwd: '/w' }],
    catalogCapabilities: async () => ({ rename: true, archive: true, delete: true }),
    renameCatalogSession: async (...args) => { calls.push(['rename', ...args]); return {}; },
    deleteCatalogSession: async (...args) => { calls.push(['delete', ...args]); return {}; },
  };
}

test('session-rename and session-delete commands validate input and forward to hub', async () => {
  const hub = fakeHub();
  const commands = createAgentCommands(hub);
  const ok1 = await runAgentCommand(commands, { op: 'session-rename', backend: 'codex', sessionId: 't1', title: ' 新标题 ', cwd: '/w' });
  assert.equal(ok1.ok, true);
  assert.deepEqual(hub.calls[0], ['rename', 'codex', 't1', ' 新标题 ', { cwd: '/w' }]);

  const bad1 = await runAgentCommand(commands, { op: 'session-rename', backend: 'codex', sessionId: 't1', title: '   ' });
  assert.equal(bad1.ok, false);
  assert.equal(bad1.error.code, 'bad-request');

  const ok2 = await runAgentCommand(commands, { op: 'session-delete', backend: 'codex', sessionId: 't2', mode: 'archive' });
  assert.equal(ok2.ok, true);
  const ok3 = await runAgentCommand(commands, { op: 'session-delete', backend: 'claude', sessionId: 't3', mode: 'delete' });
  assert.equal(ok3.ok, true);
  assert.equal(hub.calls.length, 3);

  const bad2 = await runAgentCommand(commands, { op: 'session-delete', backend: 'codex', sessionId: 't2', mode: 'nuke' });
  assert.equal(bad2.ok, false);
  assert.equal(bad2.error.code, 'bad-request');
});

test('sessions command reports backend catalog capabilities', async () => {
  const hub = fakeHub();
  const res = await runAgentCommand(createAgentCommands(hub), { op: 'sessions', backend: 'codex' });
  assert.equal(res.ok, true);
  assert.equal(res.result.sessions[0].id, 's1');
  assert.deepEqual(res.result.capabilities, { rename: true, archive: true, delete: true });
});

test('HTTP POST /sessions/actions routes rename/archive/delete and rejects bad requests', async (t) => {
  const hub = fakeHub();
  hub.deleteCatalogSession = async (backend, sessionId, opts) => {
    if (opts.mode === 'archive' && backend === 'claude') throw new AgentError('unsupported', 'cannot archive');
    hub.calls.push(['delete', backend, sessionId, opts]);
  };
  const routes = createAgentRoutes({
    send: (res, code, obj) => { res.writeHead(code, { 'content-type': 'application/json' }); res.end(JSON.stringify(obj)); },
    getHub: () => hub,
  });
  const server = createServer((req, res) => {
    const url = new URL(req.url, 'http://localhost');
    routes.handle(req, res, url.pathname, url);
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => server.close());
  const base = `http://127.0.0.1:${server.address().port}/dsh-go/v1/agent-backends/sessions/actions`;

  const post = (body) => fetch(base, { method: 'POST', body: JSON.stringify(body) });
  const r1 = await post({ action: 'rename', backend: 'codex', sessionId: 'a', title: '名字' });
  assert.equal(r1.status, 200);
  assert.deepEqual(await r1.json(), { v: 1, ok: true });
  assert.deepEqual(hub.calls[0], ['rename', 'codex', 'a', '名字', { cwd: undefined }]);

  assert.equal((await post({ action: 'archive', backend: 'codex', sessionId: 'b' })).status, 200);
  const r3 = await post({ action: 'delete', backend: 'claude', sessionId: 'c' });
  assert.equal(r3.status, 200);

  const r4 = await post({ action: 'archive', backend: 'claude', sessionId: 'c' });
  assert.equal(r4.status, 400);
  assert.equal((await r4.json()).error.code, 'unsupported');

  assert.equal((await post({ action: 'bogus', backend: 'codex', sessionId: 'b' })).status, 400);
  assert.equal((await post({ action: 'delete' })).status, 400);
  assert.equal((await fetch(base)).status, 405);
});
