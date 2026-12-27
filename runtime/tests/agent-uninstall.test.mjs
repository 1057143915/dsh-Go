import assert from 'node:assert/strict';
import { existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { agyRelease, installationOf, uninstallAgent } from '../bridge/dsh-go-bridge/lib/agents/agent-install.js';

test('uninstallAgent removes the claude-sdk directory inside dataRoot, resets the module hook and keeps siblings', async () => {
  const dataRoot = mkdtempSync(join(tmpdir(), 'dsh-uninstall-sdk-'));
  try {
    const sdkDir = join(dataRoot, 'claude-sdk');
    mkdirSync(sdkDir, { recursive: true });
    writeFileSync(join(sdkDir, 'package.json'), '{}');
    const sibling = join(dataRoot, 'keep-me');
    mkdirSync(sibling);
    const calls = [];
    const module = { CLAUDE_SDK_VERSION: '0.0.0', useClaudeSdkModule: (...args) => calls.push(args) };
    const r = await uninstallAgent('claude', module, dataRoot);
    assert.equal(r.ok, true, JSON.stringify(r.tail));
    assert.equal(existsSync(sdkDir), false);
    assert.equal(existsSync(sibling), true);
    assert.deepEqual(calls, [[undefined, undefined]]);
  } finally {
    rmSync(dataRoot, { recursive: true, force: true });
  }
});

test('uninstallAgent deletes only the agy binary and runs session/channel cleanup before binary removal', async () => {
  const oldDir = agyRelease.dir;
  const binDir = mkdtempSync(join(tmpdir(), 'dsh-uninstall-agy-'));
  const dataRoot = mkdtempSync(join(tmpdir(), 'dsh-uninstall-data-'));
  agyRelease.dir = binDir;
  try {
    const agyPath = join(binDir, 'agy');
    writeFileSync(agyPath, 'bin');
    writeFileSync(join(binDir, 'other-cli'), 'keep');
    const order = [];
    const r = await uninstallAgent('acp:agy', {}, dataRoot, {
      deleteSessions: true,
      deleteCredentials: true,
      deleteSessionData: async () => { order.push(['sessions', existsSync(agyPath)]); },
      unbindChannel: async () => { order.push(['channel', existsSync(agyPath)]); },
    });
    assert.equal(r.ok, true);
    assert.deepEqual(r.tail, []);
    assert.deepEqual(order, [['sessions', true], ['channel', true]]);
    assert.equal(existsSync(agyPath), false);
    assert.equal(existsSync(join(binDir, 'other-cli')), true);
  } finally {
    agyRelease.dir = oldDir;
    rmSync(binDir, { recursive: true, force: true });
    rmSync(dataRoot, { recursive: true, force: true });
  }
});

test('uninstallAgent keeps program result ok while surfacing optional cleanup warnings, and covers all 7 agents', async () => {
  const oldDir = agyRelease.dir;
  const binDir = mkdtempSync(join(tmpdir(), 'dsh-uninstall-warn-'));
  agyRelease.dir = binDir;
  try {
    writeFileSync(join(binDir, 'agy'), 'bin');
    const r = await uninstallAgent('acp:agy', {}, binDir, {
      deleteSessions: true,
      deleteSessionData: async () => { throw new Error('2 locked'); },
    });
    assert.equal(r.ok, true);
    assert.equal(r.tail.length, 1);
    assert.match(r.tail[0], /Session cleanup incomplete/);
    const mod = { CLAUDE_SDK_VERSION: '0.0.0' };
    for (const id of ['claude', 'codex', 'acp:pi', 'acp:agy', 'acp:gemini', 'acp:qwen', 'acp:opencode']) {
      assert.ok(installationOf(id, mod), `${id} should be uninstallable`);
    }
    const unknown = await uninstallAgent('acp:custom-x', mod, binDir);
    assert.equal(unknown.ok, false);
  } finally {
    agyRelease.dir = oldDir;
    rmSync(binDir, { recursive: true, force: true });
  }
});
