import assert from 'node:assert/strict';
import { readFileSync, writeFileSync, mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import net from 'node:net';
import test from 'node:test';

const root = new URL('../..', import.meta.url).pathname;
const diffText = readFileSync(join(root, 'runtime/patches/companion/dsh-tool-bash.diff'), 'utf8');
const lines = diffText.split('\n');

function slicePlus(startMarker, endMarker) {
  const start = lines.indexOf('+' + startMarker);
  const end = lines.indexOf('+' + endMarker);
  assert(start >= 0 && end > start, `marker block ${startMarker} missing in diff`);
  return lines.slice(start + 1, end).map(l => l.replace(/^\+/, '')).join('\n');
}

const pureStartLine = lines.indexOf('+// [brick-guard:pure:start]');
const pureEndLine = lines.indexOf('+function bgBridgeConfig() {');
const pureBlock = lines.slice(pureStartLine + 1, pureEndLine).map(l => l.replace(/^\+/, '')).join('\n');
const pureCode = pureBlock + '\nexport { bgDecide, bgParseKernelBl, bgNeedsBlState };\n';
const pureMod = await import('data:text/javascript;base64,' + Buffer.from(pureCode).toString('base64'));

const fullCode = 'import fs from "node:fs";\nimport net from "node:net";\n' + slicePlus('// [brick-guard:pure:start]', '// [brick-guard:all:end]') + '\nexport { dshGoBrickGuardWrapBash };\n';

test('bash brick-guard matches all shared Kotlin test vectors', () => {
  const cases = JSON.parse(readFileSync(join(root, 'app/android/app/src/test/resources/brick-guard-cases.json'), 'utf8'));
  assert(cases.length >= 40);
  for (const c of cases) {
    const missing = new Set(c.missingPartitions || []);
    const v = pureMod.bgDecide(c.cmd, {
      blUnlocked: c.bl,
      slot: '_a',
      workdir: null,
      partitionExists: (label) => !missing.has(label),
      canonicalPath: (p) => p,
    });
    assert.equal(v.type, c.expect, `${c.name}: ${c.cmd}`);
    if (v.type === 'Confirm') assert(v.sentence.includes('操作类型：'), `${c.name}: missing Chinese action label`);
    if (c.needsBl !== undefined) {
      assert.equal(pureMod.bgNeedsBlState(c.cmd), c.needsBl, `needsBl ${c.name}`);
    }
  }
});

test('bootloader unlock parser resolves priority and conflicts conservatively', () => {
  const r1 = pureMod.bgParseKernelBl('androidboot.vbmeta.device_state = "unlocked"\nandroidboot.verifiedbootstate = "orange"\nandroidboot.slot_suffix = "_a"', 'androidboot.slot_suffix=_b');
  assert.equal(r1.blUnlocked, true);
  assert.equal(r1.slot, '_a'); // bootconfig and cmdline merge map appends; first is bootconfig

  const conflict = pureMod.bgParseKernelBl('androidboot.vbmeta.device_state = "unlocked"', 'androidboot.vbmeta.device_state=locked');
  assert.equal(conflict.blUnlocked, false);

  const samsungLocked = pureMod.bgParseKernelBl('', 'androidboot.verifiedbootstate=green');
  assert.equal(samsungLocked.blUnlocked, false);
  const samsungOrange = pureMod.bgParseKernelBl('', 'androidboot.verifiedbootstate=orange');
  assert.equal(samsungOrange.blUnlocked, true);
  const missing = pureMod.bgParseKernelBl(null, null);
  assert.equal(missing.blUnlocked, false);
});

test('bash wrapper hard-blocks locally and honours bridge card decision fail-closed', async () => {
  const mod = await import('data:text/javascript;base64,' + Buffer.from(fullCode).toString('base64'));
  const tmp = mkdtempSync(join(tmpdir(), 'bg-mock-bridge-'));
  let nextDecision = 'ALLOW_ONCE';
  const requests = [];
  const server = net.createServer((sock) => {
    let buf = '';
    sock.on('data', (chunk) => {
      buf += chunk.toString('utf8');
      let idx;
      while ((idx = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, idx); buf = buf.slice(idx + 1);
        if (!line.trim()) continue;
        const msg = JSON.parse(line);
        if (msg.dshPhone === 1) {
          if (msg.token !== 'test-token') sock.destroy();
          continue;
        }
        requests.push(msg.params?.name);
        const out = JSON.stringify({ decision: nextDecision });
        sock.write(JSON.stringify({
          jsonrpc: '2.0', id: msg.id,
          result: { content: [{ type: 'text', text: out }], isError: false },
        }) + '\n');
      }
    });
  });
  await new Promise(r => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  const cfgPath = join(tmp, 'bridge.json');
  writeFileSync(cfgPath, JSON.stringify({ tcpPort: port, token: 'test-token' }));
  process.env.DSH_GO_BRICKGUARD_CONFIG = cfgPath;
  // Fresh module instance so bgBlPromise cache does not leak between tests.
  const mod2 = await import('data:text/javascript;base64,' + Buffer.from(fullCode + '\n// inst2').toString('base64'));

  try {
    let execCount = 0;
    const fakeDef = {
      name: 'bash',
      execute: async (args) => {
        execCount++;
        return {
          kind: 'foreground', cwd: '/root', exitCode: 0, signal: null, timedOut: false, aborted: false,
          timeoutMs: 30000, stdout: { text: 'ran-ok', truncated: false }, stderr: { text: '', truncated: false },
        };
      },
    };
    const wrapped = mod2.dshGoBrickGuardWrapBash(fakeDef);

    // 1. Hard-block: never calls bridge or original execute.
    const b = await wrapped.execute({ command: 'dd if=/sdcard/a.img of=/dev/block/by-name/xbl' }, {});
    assert.equal(b.exitCode, 126);
    assert.match(b.stderr.text, /errorCode=brickGuardBlocked/);
    assert.equal(execCount, 0);
    assert.equal(requests.length, 0);

    // 2. W1 confirm approved -> runs and appends postNote.
    const ok = await wrapped.execute({ command: 'rm -rf /data/adb/modules/W1测试' }, {});
    assert.equal(ok.exitCode, 0);
    assert.equal(execCount, 1);
    assert.equal(requests.length, 1);
    assert.match(ok.stderr.text, /mkdir -p/);

    // 3. W1 confirm denied -> does not execute.
    nextDecision = 'DENY';
    const denied = await wrapped.execute({ command: 'rm -rf /data/adb/modules/W1测试' }, {});
    assert.equal(denied.exitCode, 126);
    assert.equal(execCount, 1);

    // 4. Bridge unreachable -> fail-closed (no execution).
    process.env.DSH_GO_BRICKGUARD_CONFIG = join(tmp, 'nonexistent.json');
    const mod3 = await import('data:text/javascript;base64,' + Buffer.from(fullCode + '\n// inst3').toString('base64'));
    const unavail = await mod3.dshGoBrickGuardWrapBash(fakeDef).execute({ command: 'rm -rf /data/adb/modules/W1测试' }, {});
    assert.equal(unavail.exitCode, 126);
    assert.equal(execCount, 1);
  } finally {
    delete process.env.DSH_GO_BRICKGUARD_CONFIG;
    server.close();
    rmSync(tmp, { recursive: true, force: true });
  }
});
