// Native saved-session deletion for external CLIs whose ACP server does not advertise session/delete.
import { spawn } from 'node:child_process';
import { existsSync, readFileSync, readdirSync, realpathSync, renameSync, unlinkSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { basename, join, resolve, sep } from 'node:path';
import { AgentError } from './hub.js';
import { deleteGeminiCatalogSession } from './gemini-catalog.js';

const SAFE_SESSION_ID = /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/;

export function supportsNativeSessionDelete(backendId) {
  return backendId === 'acp:agy' || backendId === 'acp:pi' || backendId === 'acp:opencode' || backendId === 'acp:gemini';
}

function checkId(sessionId) {
  if (typeof sessionId !== 'string' || !SAFE_SESSION_ID.test(sessionId)) {
    throw new AgentError('bad-request', 'invalid sessionId');
  }
}

function expandHome(value) {
  const s = value.trim();
  return s === '~' ? homedir() : s.startsWith('~/') ? join(homedir(), s.slice(2)) : s;
}

function walkJsonl(dir, out, depth = 0) {
  if (depth > 6) return;
  let entries;
  try { entries = readdirSync(dir, { withFileTypes: true }); } catch { return; }
  for (const e of entries) {
    const p = join(dir, e.name);
    if (e.isDirectory()) walkJsonl(p, out, depth + 1);
    else if (e.isFile() && e.name.endsWith('.jsonl')) out.push(p);
  }
}

function runAgyClean(agyBin, sessionId) {
  const bin = typeof agyBin === 'string' && agyBin.trim() ? agyBin.trim() : 'agy';
  return new Promise((resolvePromise, reject) => {
    const child = spawn(bin, ['conversations', 'clean', '--yes', '--', sessionId], {
      stdio: ['ignore', 'pipe', 'pipe'],
      env: process.env,
    });
    let stderr = '';
    let settled = false;
    const timer = setTimeout(() => {
      if (settled) return;
      settled = true;
      child.kill('SIGKILL');
      reject(new AgentError('bad-request', 'agy conversations clean timed out'));
    }, 30_000);
    child.stderr.on('data', d => { if (stderr.length < 4096) stderr += d.toString('utf8'); });
    child.on('error', error => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      reject(new AgentError('unsupported', `agy could not start: ${error.message}`));
    });
    child.on('close', code => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      if (code === 0) resolvePromise();
      else reject(new AgentError('bad-request', (stderr.trim() || `agy conversations clean exited ${code}`).slice(0, 400)));
    });
  });
}

// OpenCode ACP advertises close/fork/list/resume only (no session/delete); its own
// CLI deletes the session row and cascade children from its SQLite store.
function runOpenCodeDelete(opencodeBin, sessionId) {
  const bin = typeof opencodeBin === 'string' && opencodeBin.trim() ? opencodeBin.trim() : 'opencode';
  return new Promise((resolvePromise, reject) => {
    const child = spawn(bin, ['session', 'delete', sessionId], {
      stdio: ['ignore', 'pipe', 'pipe'],
      env: process.env,
    });
    let output = '';
    let settled = false;
    const timer = setTimeout(() => {
      if (settled) return;
      settled = true;
      child.kill('SIGKILL');
      reject(new AgentError('bad-request', 'opencode session delete timed out'));
    }, 30_000);
    const collect = (d) => { if (output.length < 4096) output += d.toString('utf8'); };
    child.stdout.on('data', collect);
    child.stderr.on('data', collect);
    child.on('error', error => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      reject(new AgentError('unsupported', `opencode could not start: ${error.message}`));
    });
    child.on('close', code => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      if (code === 0) resolvePromise();
      else reject(new AgentError('bad-request', (output.trim() || `opencode session delete exited ${code}`).slice(0, 400)));
    });
  });
}

function removePiSession(sessionId, options) {
  const dirEnv = process.env.PI_CODING_AGENT_DIR;
  const agentDir = options.piAgentDir ?? (dirEnv && dirEnv.trim() ? resolve(expandHome(dirEnv)) : join(homedir(), '.pi', 'agent'));
  const sessionsRootPath = join(agentDir, 'sessions');
  const mapPath = options.piMapPath ?? join(homedir(), '.pi', 'pi-acp', 'session-map.json');

  let mapDb;
  try { mapDb = JSON.parse(readFileSync(mapPath, 'utf8')); } catch { mapDb = undefined; }
  const entry = mapDb?.version === 1 && mapDb.sessions ? mapDb.sessions[sessionId] : undefined;

  if (existsSync(sessionsRootPath)) {
    const sessionsRoot = realpathSync(sessionsRootPath);
    const candidates = new Set();
    if (entry && typeof entry.sessionFile === 'string' && entry.sessionFile.trim()) candidates.add(entry.sessionFile);
    const suffix = `_${sessionId}.jsonl`;
    const all = [];
    walkJsonl(sessionsRoot, all);
    for (const file of all) {
      if (basename(file).endsWith(suffix) || basename(file) === `${sessionId}.jsonl`) candidates.add(file);
    }
    for (const candidate of candidates) {
      if (!candidate.endsWith('.jsonl') || !existsSync(candidate)) continue;
      const real = realpathSync(candidate);
      // Never follow a symlink or mapped path outside the sessions root.
      if (!real.startsWith(sessionsRoot + sep)) continue;
      unlinkSync(real);
    }
  }

  if (mapDb?.version === 1 && mapDb.sessions && Object.hasOwn(mapDb.sessions, sessionId)) {
    delete mapDb.sessions[sessionId];
    const tmp = `${mapPath}.tmp-${process.pid}`;
    writeFileSync(tmp, JSON.stringify(mapDb, null, 2) + '\n', 'utf8');
    renameSync(tmp, mapPath);
  }
}

export async function nativeDeleteCatalogSession(backendId, sessionId, options = {}) {
  if (!supportsNativeSessionDelete(backendId)) return false;
  checkId(sessionId);
  if (backendId === 'acp:agy') {
    await runAgyClean(options.agyBin, sessionId);
  } else if (backendId === 'acp:opencode') {
    await runOpenCodeDelete(options.opencodeBin, sessionId);
  } else if (backendId === 'acp:gemini') {
    await deleteGeminiCatalogSession(options.dataRoot, sessionId);
  } else {
    removePiSession(sessionId, options);
  }
  return true;
}
