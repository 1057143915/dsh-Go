import assert from 'node:assert/strict';
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { nativeDeleteCatalogSession } from '../bridge/dsh-go-bridge/lib/agents/native-session-delete.js';

test('agy delete invokes official clean CLI with -- separator and rejects bad ids', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'agy-del-'));
  try {
    const logFile = join(dir, 'args.txt');
    const bin = join(dir, 'fake-agy.sh');
    writeFileSync(bin, `#!/bin/sh\nprintf '%s\\n' "$@" > '${logFile}'\n`);
    chmodSync(bin, 0o755);
    const ok = await nativeDeleteCatalogSession('acp:agy', '3cad1ac1-05ae-46a3-84f2-9cddb6c9bc08', { agyBin: bin });
    assert.equal(ok, true);
    assert.equal(readFileSync(logFile, 'utf8').trim().split('\n').join('|'), 'conversations|clean|--yes|--|3cad1ac1-05ae-46a3-84f2-9cddb6c9bc08');
    await assert.rejects(() => nativeDeleteCatalogSession('acp:agy', '../etc/passwd', { agyBin: bin }), /invalid sessionId/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('pi delete removes jsonl inside sessions root and updates map, never touches outside files', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'pi-del-'));
  try {
    const agentDir = join(dir, 'agent');
    const sub = join(agentDir, 'sessions', '--root-workspace--');
    mkdirSync(sub, { recursive: true });
    const id = '01a2b2e1-139a-7529-b6d2-ef84e2d808f0';
    const jsonl = join(sub, `2026-01-01_${id}.jsonl`);
    writeFileSync(jsonl, '{"type":"session"}\n');
    const outside = join(dir, 'keep-outside.jsonl');
    writeFileSync(outside, 'keep');
    const mapDir = join(dir, 'pi-acp');
    mkdirSync(mapDir, { recursive: true });
    const mapPath = join(mapDir, 'session-map.json');
    // map entry points outside sessions root on purpose: realpath boundary must refuse it
    writeFileSync(mapPath, JSON.stringify({ version: 1, sessions: { [id]: { sessionId: id, sessionFile: outside }, other: { sessionFile: join(sub, 'keep.jsonl') } } }));

    const ok = await nativeDeleteCatalogSession('acp:pi', id, { piAgentDir: agentDir, piMapPath: mapPath });
    assert.equal(ok, true);
    assert.equal(existsSync(jsonl), false, 'matching jsonl inside sessions root removed');
    assert.equal(existsSync(outside), true, 'outside sessions root file never deleted');
    const after = JSON.parse(readFileSync(mapPath, 'utf8'));
    assert.equal(after.sessions[id], undefined);
    assert.ok(after.sessions.other);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('opencode delete invokes official session delete CLI and validates id', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'oc-del-'));
  try {
    const logFile = join(dir, 'args.txt');
    const bin = join(dir, 'fake-opencode.sh');
    writeFileSync(bin, `#!/bin/sh\nprintf '%s\\n' "$@" > '${logFile}'\n`);
    chmodSync(bin, 0o755);
    const ok = await nativeDeleteCatalogSession('acp:opencode', 'ses_d4c85518dffeR1peYk4hQwSJ5Q', { opencodeBin: bin });
    assert.equal(ok, true);
    assert.equal(readFileSync(logFile, 'utf8').trim().split('\n').join('|'), 'session|delete|ses_d4c85518dffeR1peYk4hQwSJ5Q');
    await assert.rejects(() => nativeDeleteCatalogSession('acp:opencode', '../bad', { opencodeBin: bin }), /invalid sessionId/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
