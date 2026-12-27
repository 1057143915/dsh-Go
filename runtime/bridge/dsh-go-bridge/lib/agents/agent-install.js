// Installs a backend's command on the host: the Claude SDK into the bridge's
// data directory, Codex and Pi with `npm install --global` (on a phone that is
// /usr/local, kept across engine upgrades), agy from its release manifest the
// way its official install.sh does, in Node because a phone has no curl. No
// login, session or input here.
import { createHash } from 'node:crypto';
import { chmodSync, copyFileSync, createWriteStream, existsSync, mkdirSync, mkdtempSync, renameSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve, sep } from 'node:path';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { claudeSdkDir, installClaudeSdk } from './claude-sdk.js';
import { cleanAgentDiagnostic } from './diagnostics.js';
import { installPackages, managerCommand, runManager } from './package-install.js';

const CODEX_VERSION = '0.180.0';
const PI_VERSION = '1.12.0';
const PI_ACP_VERSION = '0.0.36';
const GEMINI_VERSION = '0.74.1';
const OPENCODE_VERSION = '1.19.6';
const QWEN_VERSION = '0.32.0';
const MB = 1 << 20;

/** install.sh's Linux platform names. Its musl probes, with the musl loader standing in for `ldd /bin/ls`. */
function agyPlatform() {
  const arch = { x64: 'amd64', arm64: 'arm64' }[process.arch];
  if (process.platform !== 'linux' || !arch) return undefined;
  const musl = ['libc.musl-x86_64.so.1', 'libc.musl-aarch64.so.1', 'ld-musl-x86_64.so.1', 'ld-musl-aarch64.so.1']
    .some(name => existsSync(`/lib/${name}`));
  return `linux_${arch}${musl ? '_musl' : ''}`;
}

/** Where agy comes from and goes; tests point it at a local server and directory. */
export const agyRelease = {
  manifests: 'https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests',
  platform: agyPlatform(),
  dir: '/usr/local/bin',
};

/** What installing `id` puts on this host, when the bridge can install it. */
export function installationOf(id, module) {
  if (id === 'claude') return { kind: 'claude-sdk', version: module.CLAUDE_SDK_VERSION };
  if (id === 'codex') return { kind: 'npm-global', version: CODEX_VERSION, packages: [{ name: '@openai/codex', version: CODEX_VERSION }] };
  if (id === 'acp:pi') {
    return { kind: 'npm-global', version: PI_VERSION,
      packages: [{ name: '@earendil-works/pi-coding-agent', version: PI_VERSION }, { name: 'pi-acp', version: PI_ACP_VERSION }] };
  }
  if (id === 'acp:gemini') return { kind: 'npm-global', version: GEMINI_VERSION, packages: [{ name: '@google/gemini-cli', version: GEMINI_VERSION }] };
  if (id === 'acp:qwen') return { kind: 'npm-global', version: QWEN_VERSION, packages: [{ name: '@qwen-code/qwen-code', version: QWEN_VERSION }] };
  if (id === 'acp:opencode') return { kind: 'npm-global', version: OPENCODE_VERSION, packages: [{ name: 'opencode-ai', version: OPENCODE_VERSION }] };
  // The release manifest names the version, so there is none to pin.
  if (id === 'acp:agy' && agyRelease.platform) return { kind: 'agy-release', version: 'latest' };
  return undefined;
}

async function download(url, signal) {
  const response = await fetch(url, { signal });
  if (!response.ok) throw new Error(`Download failed: HTTP ${response.status} from ${new URL(url).host}`);
  return response;
}

/** Fetch the manifest, check the payload's SHA-512, take `antigravity` out of a .tar.gz, rename it into place. */
async function installAgy({ signal, onProgress }) {
  const tail = [];
  const line = text => {
    tail.push(text);
    onProgress?.({ stage: 'output', manager: 'agy', text });
  };
  onProgress?.({ stage: 'starting', manager: 'agy' });
  const dir = mkdtempSync(join(tmpdir(), 'dsh-agent-install-'));
  try {
    const { version = 'latest', url, sha512 } = await (await download(`${agyRelease.manifests}/${agyRelease.platform}.json`, signal)).json();
    if (typeof url !== 'string' || !/^[0-9a-f]{128}$/i.test(sha512)) throw new Error('The agy release manifest has no download URL or SHA-512.');
    const response = await download(url, signal);
    const total = Number(response.headers.get('content-length')) || 0;
    const size = received => `${Math.round(received / MB)}${total ? `/${Math.round(total / MB)}` : ''} MB`;
    line(`Downloading agy ${version} (${size(0)})`);
    const payload = join(dir, 'payload');
    const hash = createHash('sha512');
    let received = 0, reported = 0;
    await pipeline(Readable.fromWeb(response.body), async function* (chunks) {
      for await (const chunk of chunks) {
        hash.update(chunk);
        received += chunk.length;
        if (received - reported >= 8 * MB) line(`Downloaded ${size(reported = received)}`);
        yield chunk;
      }
    }, createWriteStream(payload), { signal });
    if (hash.digest('hex') !== sha512.toLowerCase()) {
      line('The download does not match the release checksum; nothing was installed.');
      return { code: 1, tail };
    }
    let binary = payload;
    if (url.includes('.tar.gz')) {
      const extracted = await runManager({ file: 'tar', args: [] }, ['-xzf', 'payload', 'antigravity'], { cwd: dir, signal, onLine: line });
      if (extracted.code !== 0) return { code: extracted.code, tail };
      binary = join(dir, 'antigravity');
    }
    signal?.throwIfAborted();
    mkdirSync(agyRelease.dir, { recursive: true });
    const staged = join(agyRelease.dir, `.agy-${process.pid}`);
    try {
      copyFileSync(binary, staged);
      chmodSync(staged, 0o755);
      renameSync(staged, join(agyRelease.dir, 'agy'));
    } finally {
      rmSync(staged, { force: true });
    }
    line(`Installed agy ${version}.`);
    return { code: 0, tail };
  } catch (error) {
    if (!signal?.aborted) line(cleanAgentDiagnostic([error.message, error.cause?.message].filter(Boolean).join(': ')));
    return { code: null, tail };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

// Hub tracks its detection separately; it may outlive the install deadline.
async function verifyUntilStopped(verify, signal) {
  if (signal.aborted) return { installed: false };
  let stop;
  const stopped = new Promise(resolve => { stop = () => resolve({ installed: false }); });
  signal.addEventListener('abort', stop, { once: true });
  try { return await Promise.race([verify(), stopped]); }
  finally { signal.removeEventListener('abort', stop); }
}

/** `verify()` detects the backend again; an install only counts once detection finds it. */
export async function installAgent(id, module, dataRoot, { signal: shutdown, installTimeoutMs = 10 * 60_000, onProgress, verify, env } = {}) {
  // Registry checks, retries, downloads and verification share one deadline per job.
  const deadline = AbortSignal.timeout(installTimeoutMs);
  const signal = shutdown ? AbortSignal.any([shutdown, deadline]) : deadline;
  const spec = installationOf(id, module);
  if (id === 'claude') {
    const result = await installClaudeSdk(dataRoot, spec.version, { signal, onProgress, env });
    // The SDK reports every abort as cancellation in the final diagnostic.
    if (signal.reason?.name === 'TimeoutError' && !result.ok && Array.isArray(result.tail) && result.tail.length > 0) {
      result.tail[result.tail.length - 1] = 'SDK installation timed out.';
    }
    return result;
  }
  const manager = spec.kind === 'agy-release' ? 'agy' : 'npm';
  try {
    const result = spec.kind === 'agy-release'
      ? await installAgy({ signal, onProgress })
      : await installPackages(spec.packages, { global: true, signal, onProgress, env });
    let ok = result.code === 0 && !signal.aborted;
    if (ok) {
      const detected = await verifyUntilStopped(verify, signal);
      ok = detected.installed;
      if (!ok && !signal.aborted) result.tail.push(cleanAgentDiagnostic(detected.hint ?? 'The installed command was not found on this host.'));
    }
    if (signal.aborted) {
      ok = false;
      result.tail.push(signal.reason?.name === 'TimeoutError' ? 'Agent installation timed out.' : 'Agent installation was cancelled.');
    }
    onProgress?.({ stage: ok ? 'complete' : 'failed', manager });
    return ok ? { ok: true } : { ok: false, tail: result.tail.slice(-20) };
  } catch (error) {
    onProgress?.({ stage: 'failed', manager });
    return { ok: false, tail: [cleanAgentDiagnostic(error.message)] };
  }
}

/** Removes what `installAgent` put on this host. History and channel cleanup run first while CLIs still exist. */
export async function uninstallAgent(id, module, dataRoot, {
  signal, onProgress, env, deleteSessions = false, deleteCredentials = false,
  deleteSessionData, unbindChannel,
} = {}) {
  const spec = installationOf(id, module);
  if (!spec) return { ok: false, tail: [`${id} has nothing to uninstall`] };
  const manager = spec.kind === 'agy-release' ? 'agy' : 'npm';
  const progress = (stage, details = {}) => onProgress?.({ stage, manager, ...details });
  const warnings = [];
  try {
    if (deleteSessions && deleteSessionData) {
      progress('output', { text: 'Removing local session history...' });
      try { await deleteSessionData(); } catch (error) { warnings.push(`Session cleanup incomplete: ${cleanAgentDiagnostic(error?.message || String(error))}`); }
    }
    if (deleteCredentials && unbindChannel) {
      progress('output', { text: 'Unbinding channel and saved API keys...' });
      try { await unbindChannel(); } catch (error) { warnings.push(`Channel cleanup incomplete: ${cleanAgentDiagnostic(error?.message || String(error))}`); }
    }
    progress('starting');
    let ok = false;
    if (spec.kind === 'claude-sdk') {
      const target = resolve(claudeSdkDir(dataRoot));
      const root = resolve(dataRoot);
      if (target !== root && target.startsWith(`${root}${sep}`)) {
        rmSync(target, { recursive: true, force: true });
        module.useClaudeSdkModule?.(undefined, undefined);
      }
      ok = !existsSync(claudeSdkDir(dataRoot));
    } else if (spec.kind === 'agy-release') {
      const target = join(agyRelease.dir, 'agy');
      rmSync(target, { force: true });
      ok = !existsSync(target);
    } else {
      const npm = managerCommand('npm', { env: env ?? process.env });
      if (!npm) return { ok: false, tail: ['npm was not found on this host.'] };
      const result = await runManager(npm, ['uninstall', '--global', '--no-audit', '--no-fund', ...spec.packages.map(pkg => pkg.name)], {
        signal,
        env,
        onLine: text => progress('output', { text }),
      });
      ok = result.code === 0 && !signal?.aborted;
      if (!ok) {
        progress('failed');
        return { ok: false, tail: [...warnings, ...result.tail.slice(-20)] };
      }
    }
    if (!ok || signal?.aborted) {
      progress('failed');
      return { ok: false, tail: [...warnings, signal?.aborted ? 'Agent uninstall was cancelled.' : 'Agent uninstall did not remove its component.'] };
    }
    progress('complete');
    return { ok: true, tail: warnings };
  } catch (error) {
    progress('failed');
    return { ok: false, tail: [...warnings, cleanAgentDiagnostic(error.message)] };
  }
}
