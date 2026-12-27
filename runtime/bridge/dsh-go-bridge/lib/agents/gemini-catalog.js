// Gemini CLI 0.74+ ACP advertises neither session/list nor session/delete (only loadSession
// + session/close), so the backend's ACP catalog.list() always returns []. List and delete
// saved conversations directly from Gemini CLI's own session-*.jsonl store instead.
import { existsSync } from 'node:fs';
import { readFile, readdir, realpath, stat, unlink } from 'node:fs/promises';
import { homedir } from 'node:os';
import { join, sep } from 'node:path';
import { channelHomeDir } from './acp-env.js';

const TITLE_LIMIT = 80;

// Only list chats from the home Gemini actually runs with right now; session/load looks in that home
// alone, so listing both homes would offer rows that always fail to resume.
export function geminiTmpRoots(dataRoot) {
  const channelTmp = dataRoot ? join(channelHomeDir(dataRoot, 'acp:gemini'), '.gemini', 'tmp') : null;
  const channelHomeActive = channelTmp !== null && existsSync(join(channelHomeDir(dataRoot, 'acp:gemini'), '.gemini', 'settings.json'));
  return [channelHomeActive ? channelTmp : join(homedir(), '.gemini', 'tmp')];
}

function toMs(value) {
  if (typeof value !== 'string' || !value) return undefined;
  const ms = Date.parse(value);
  return Number.isFinite(ms) && ms > 0 ? ms : undefined;
}

function userText(content) {
  if (typeof content === 'string') return content;
  if (!Array.isArray(content)) return '';
  return content.map(c => (typeof c?.text === 'string' ? c.text : '')).join(' ').trim();
}

async function readSessionRow(file, cwd, fallbackMtimeMs) {
  let text;
  try {
    text = await readFile(file, 'utf8');
  } catch {
    return undefined;
  }
  const lines = text.split('\n');
  let meta;
  try { meta = JSON.parse(lines[0]); } catch { return undefined; }
  const id = meta?.sessionId;
  if (typeof id !== 'string' || !id || (meta.kind && meta.kind !== 'main')) return undefined;

  let title = '';
  let lastMs;
  for (let i = 1; i < lines.length; i++) {
    const line = lines[i].trim();
    if (!line) continue;
    let rec;
    try { rec = JSON.parse(line); } catch { continue; }
    const stamp = toMs(rec?.$set?.lastUpdated) ?? toMs(rec?.timestamp);
    if (stamp !== undefined && (lastMs === undefined || stamp > lastMs)) lastMs = stamp;
    if (title) continue;
    if (rec?.type !== 'user') continue;
    const prompt = userText(rec.content);
    // First user line in Gemini's jsonl is an injected context preamble, not the user's prompt.
    if (!prompt || prompt.startsWith('<session_context>')) continue;
    const first = prompt.split(/\r?\n/, 1)[0].trim();
    const chars = Array.from(first);
    title = chars.length > TITLE_LIMIT ? `${chars.slice(0, TITLE_LIMIT - 1).join('')}…` : first;
  }
  if (!title) return undefined;
  return {
    id,
    title: { text: title },
    cwd: cwd || undefined,
    createdAt: toMs(meta.startTime),
    updatedAt: lastMs ?? fallbackMtimeMs,
  };
}

async function sessionFilesInRoots(roots) {
  const byId = new Map();
  for (const root of roots) {
    let realRoot;
    try { realRoot = await realpath(root); } catch { continue; }
    let projects;
    try { projects = await readdir(root, { withFileTypes: true }); } catch { continue; }
    for (const project of projects) {
      if (!project.isDirectory()) continue;
      const projectDir = join(root, project.name);
      let cwd = '';
      try { cwd = (await readFile(join(projectDir, '.project_root'), 'utf8')).trim(); } catch {}
      const chatsDir = join(projectDir, 'chats');
      let chats;
      try { chats = await readdir(chatsDir, { withFileTypes: true }); } catch { continue; }
      for (const chat of chats) {
        if (!chat.isFile() || !chat.name.startsWith('session-') || !chat.name.endsWith('.jsonl')) continue;
        const file = join(chatsDir, chat.name);
        // Never follow symlinks outside the Gemini tmp root.
        let realFile;
        try { realFile = await realpath(file); } catch { continue; }
        if (!realFile.startsWith(realRoot + sep)) continue;
        const info = await stat(file).catch(() => undefined);
        if (!info) continue;
        const row = await readSessionRow(file, cwd, info.mtimeMs);
        if (row && !byId.has(row.id)) byId.set(row.id, { row, file: realFile });
      }
    }
  }
  return byId;
}

export async function listGeminiCatalogSessions(dataRoot) {
  const byId = await sessionFilesInRoots(geminiTmpRoots(dataRoot));
  return [...byId.values()]
    .map(entry => entry.row)
    .sort((a, b) => (b.updatedAt ?? 0) - (a.updatedAt ?? 0));
}

export async function deleteGeminiCatalogSession(dataRoot, sessionId) {
  const byId = await sessionFilesInRoots(geminiTmpRoots(dataRoot));
  const entry = byId.get(sessionId);
  if (!entry) return;
  await unlink(entry.file);
}
