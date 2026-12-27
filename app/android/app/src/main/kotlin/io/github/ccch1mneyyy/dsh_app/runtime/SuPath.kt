package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.os.Build
import java.util.concurrent.TimeUnit

/**
 * Finds a `su` that actually works, using the same candidate sweep as the chroot launcher.
 *
 * Why not just `/system/bin/su`:
 * - Kernel-rooted managers (KernelSU / SukiSU / APatch) serve su only at that virtual path
 *   and report ENOENT until the request is authorized, so `File.exists()` pre-filtering is
 *   wrong and a hard-coded path fails outright.
 * - Magisk 30.3+ injects `su` into the first PATH entry (`/product/bin` on Android 15+),
 *   so `/system/bin/su` is not there at all. Android 13 + Magisk 27001 still had it, which
 *   is why the old hard-coded path worked there and reports `error=2` on Android 16.
 *
 * Only exit 0 with `id -u` == 0 counts: a leftover `su` on the PATH head can start and then
 * refuse the handshake, which must not be mistaken for a working root.
 */
object SuPath {
    /** Cached working path; reused by the chroot launcher across launches. */
    private const val PREFS = "dsh-root-shell-v1"
    private const val KEY = "su_path"

    /** The first attempt may wait on a human tap in the Magisk/KernelSU dialog. */
    const val AUTH_TIMEOUT_MS = 120_000L
    private const val PROBE_TIMEOUT_MS = 15_000L

    /** Candidate order for the chroot launcher. */
    fun candidates(): List<String> = buildList {
        add("/system/bin/su")
        // PATH lookup: covers Magisk 30.3+ (/product/bin/su) and any manager that exposes su
        // through the app's inherited PATH.
        add("su")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            add("/system/xbin/su")
            add("/sbin/su")
            add("/su/bin/su")
        }
        add("/debug_ramdisk/su")
        add("/product/bin/su")
        add("/system_ext/bin/su")
        add("/vendor/bin/su")
        add("/odm/bin/su")
        add("/data/adb/ksu/bin/su")
        add("/data/adb/ap/bin/su")
        add("/data/adb/magisk/su")
    }

    fun cached(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)

    private fun remember(context: Context, path: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, path).apply()
    }

    private fun forget(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, null).apply()
    }

    /**
     * Returns a path that ran `id -u` as 0, or null when nothing on this device works.
     * Blocking: never call on the main thread — the first probe may wait for the prompt.
     */
    fun resolve(
        context: Context,
        firstBudgetMs: Long = AUTH_TIMEOUT_MS,
        probeBudgetMs: Long = PROBE_TIMEOUT_MS,
        log: (String) -> Unit,
    ): String? {
        val cached = cached(context)
        val order = buildList {
            if (cached != null) add(cached)
            for (c in candidates()) if (c != cached) add(c)
        }
        var first = true
        var denied = false
        for (candidate in order) {
            // First attempt may wait for the authorization dialog; later ones are quick.
            val budget = if (first) firstBudgetMs else minOf(firstBudgetMs, probeBudgetMs)
            first = false
            val out = probe(candidate, budget)
            if (out == null) continue
            if (out.timedOut) {
                // A pending dialog means no other candidate will do better: stop here instead
                // of stacking another 15 s on each of the remaining paths.
                log("[dsh-app] chroot su: $candidate timed out waiting for authorization")
                break
            }
            if (uidOf(out.text) == 0) {
                // A bare "su" worked only because this process' PATH found it. The chroot
                // launch clears PATH to /system/bin:/system/xbin before spawning, which
                // would hide it again (that is the Magisk 30.3+ trap), so pin the real path.
                val pinned = pin(candidate) ?: continue
                remember(context, pinned)
                log("[dsh-app] chroot su: $pinned")
                return pinned
            }
            denied = true
            log("[dsh-app] chroot su: $candidate rejected (${out.text.trim().take(60)})")
        }
        if (cached != null) forget(context)
        log(
            "[dsh-app] chroot su: no candidate returned uid 0" +
                if (denied) "; root was refused" else "; no su binary could be executed",
        )
        return null
    }

    private class Probe(val text: String, val timedOut: Boolean)

    /**
     * Turns a bare `su` into the absolute path this process' PATH resolves it to, so the
     * remembered value survives the launch environment's narrower PATH. Never filters with
     * `File.exists()`: kernel managers answer ENOENT until authorization, and here the
     * binary just ran, so `command -v` is only a name lookup.
     */
    private fun pin(candidate: String): String? {
        if (candidate.contains('/')) return candidate
        val found = try {
            val p = ProcessBuilder("/system/bin/sh", "-c", "command -v ${shellQuote(candidate)}")
                .redirectErrorStream(true).start()
            p.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8).trim().lineSequence().firstOrNull()
        } catch (_: Exception) {
            null
        }
        return found?.takeIf { it.startsWith("/") } ?: candidate
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** `su -c "id -u"`; null when the binary cannot be executed at all (ENOENT/EACCES). */
    private fun probe(path: String, timeoutMs: Long): Probe? = try {
        val p = ProcessBuilder(path, "-c", "id -u").redirectErrorStream(true).start()
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly()
            Probe("", timedOut = true)
        } else {
            Probe(p.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8), timedOut = false)
        }
    } catch (_: Exception) {
        null
    }

    /** The last line that is only digits is the uid, matching `id -u` output. */
    private fun uidOf(text: String): Int? = text.lineSequence()
        .map { it.trim() }
        .lastOrNull { it.isNotEmpty() && it.all(Char::isDigit) }
        ?.toIntOrNull()
}
