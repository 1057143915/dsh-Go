package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Repairs file permissions in the bundled rootfs before any launch mode starts.
 *
 * Two problems motivate this:
 *  - a re-unpacked/tampered rootfs can lose its executable bits, which shows up as
 *    `exec: /usr/local/bin/dsh: Permission denied` and exit 126 in every launch mode;
 *  - a too-wide credentials file is refused by the credentials plugin, and a 0777 /tmp
 *    is rejected as unsafe by DSH's spill store.
 *
 * The expensive `chmod -R 755` is stamped **per runtime version**: an engine upgrade
 * replaces the bin trees while keeping `var/lib/dsh-app`, so a version-less stamp would
 * suppress the repair exactly when it is needed. The two cheap chmods run every time.
 *
 * The guest files are owned by the app uid on a normal install, so no root is needed.
 */
object RootfsSelfHeal {
    /** Injected so JVM tests can assert the commands without touching the filesystem. */
    fun interface Chmod {
        /** Returns true on success. */
        fun run(target: File, mode: String, recursive: Boolean): Boolean
    }

    val hostChmod = Chmod { target, mode, recursive ->
        val command = if (recursive) {
            // chmod -R follows a symlink's target on Android's toybox, and the rootfs holds
            // pnpm links to /opt and /root. A dangling link can fail the whole -R even when
            // every real file is fine, which used to keep the self-heal stamp unwritten and
            // rerun all bin directories on every start. Walk only real files/dirs instead.
            val quoted = shellQuote(target.absolutePath)
            listOf(
                "/system/bin/sh",
                "-c",
                "find $quoted -type d -print0 | xargs -0 -r -n 200 /system/bin/chmod $mode; " +
                    "find $quoted -type f -print0 | xargs -0 -r -n 200 /system/bin/chmod $mode",
            )
        } else {
            listOf("/system/bin/chmod", mode, target.absolutePath)
        }
        try {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            process.inputStream.use { it.readBytes() }
            process.waitFor() == 0
        } catch (_: IOException) {
            false
        }
    }

    private val binDirs = listOf(
        "bin", "sbin", "usr/bin", "usr/sbin", "usr/local/bin", "usr/local/sbin",
        "opt/node/bin", "etc/init.d", "etc/cron.d", "etc/cron.daily", "etc/cron.hourly",
    )

    data class Result(val repaired: Boolean, val failed: List<String>, val removedLinks: List<String> = emptyList())

    /**
     * Directories where a uid-0 (real-root chroot) plugin install leaves project-registry
     * and command symlinks owned by root. The next app-uid guest cannot readlink/rename a
     * root-owned link, and DSH's boot preflight `realpath` on it aborts the launch - before
     * any guest-side cache can help. Unlike the pid/tmp probes, this must run on EVERY
     * start: a same-version over-install keeps the stamp and the pid/tmp clean, so the
     * trigger-based reclaim never fires and a stale link survives a reinstall.
     *
     * The links live inside directories the app owns, so unlink is checked against the
     * parent (app uid) and needs no su. Only uid-0 symlinks are removed: normal files and
     * app-owned links are left untouched, so a user's installed plugins are not affected
     * (pnpm rebuilds the registry link on the next install).
     */
    private val rootOwnedLinkDirs = listOf(
        "root/.dsh/profiles/web/node_modules/.bin",
        "root/.local/share/pnpm/store", // walk its version/projects subtrees
    )

    /** Injected so JVM tests can decide "root-owned" without depending on the runner's uid. */
    fun interface RootOwner {
        fun isRootOwned(path: java.nio.file.Path): Boolean
    }

    val hostRootOwner = RootOwner { path ->
        try {
            // NOFOLLOW_LINKS is essential: getOwner() follows a symlink and would report the
            // target's (app-owned) uid, hiding the root-owned link we need to remove.
            val name = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).name
            // Android reports uid 0 as "root" or "0"; a normal user is a numeric uid / u0_aN.
            name == "root" || name == "0"
        } catch (_: Exception) {
            false
        }
    }

    internal fun clearRootOwnedLinks(rootfs: File, rootOwner: RootOwner = hostRootOwner): List<String> {
        val removed = mutableListOf<String>()
        rootOwnedLinkDirs.forEach { relative ->
            val dir = File(rootfs, relative)
            if (!dir.isDirectory) return@forEach
            val walk = try {
                Files.walk(dir.toPath(), 4)
            } catch (_: Exception) {
                return@forEach
            }
            walk.use { stream ->
                stream.iterator().forEachRemaining { path ->
                    if (!Files.isSymbolicLink(path)) return@forEachRemaining
                    // Files.isSymbolicLink is NOFOLLOW by definition. Only root-owned links;
                    // an app-owned link is normal and must stay.
                    if (!rootOwner.isRootOwned(path)) return@forEachRemaining
                    if (runCatching { Files.deleteIfExists(path) }.getOrDefault(false)) {
                        removed += path.toString()
                    }
                }
            }
        }
        return removed
    }

    /**
     * Entrypoints every launch mode executes before any payload runs. The stamp is only
     * trusted when all of these are still executable, so breaking any one of them (a
     * re-unpack, a copy that drops bits) forces the expensive repair again. Both ABI
     * spellings are listed because RootfsSelfHeal does not know the build ABI; the other
     * one simply does not exist in a single-ABI rootfs.
     */
    private val entrypoints = listOf(
        "usr/local/bin/dsh", "opt/node/bin/node", "usr/bin/env", "bin/sh",
        "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
        "usr/lib/x86_64-linux-gnu/ld-linux-x86-64.so.2",
    )

    /** Bind-mount sources the launchers reference; a cleanup tool may have removed them. */
    private val bindSources = listOf("var/lib/dsh-app/empty", "var/lib/dsh-app/shm")

    /**
     * Directories a uid-0 guest can leave root-owned. Kept in sync with ChrootLaunch's
     * exit cleanup, which is the same list minus the mount-sensitive prefixes.
     */
    private val ownerDirs = listOf(
        // Only trees a uid-0 guest actually writes. Chowning all of usr/bin/sbin made every
        // chroot start scan the whole rootfs; usr/local is the only writable part of usr here.
        "root", "home", "opt", "var", "tmp", "etc", "usr/local",
    )

    /** The `su -c` payload: hand every uid-0 entry back to the app, then restore `/tmp`. */
    internal fun reclaimScript(rootfs: File, appUid: Int): String {
        val tmp = shellQuote(File(rootfs, "tmp").absolutePath)
        val roots = ownerDirs.map { File(rootfs, it) }
            .filter { it.isDirectory }
            .joinToString(" ") { shellQuote(it.absolutePath) }
        if (roots.isEmpty()) return "chmod 1777 $tmp 2>/dev/null || :"
        // `-h` is essential: by default chown follows a symlink and changes its target
        // (already app-owned), leaving a root-owned link itself untouched. pnpm's project
        // registry links under root/.local are exactly this case - a root-owned link that
        // the app uid cannot readlink/rename in a fake-root guest, and that fails DSH's
        // startup preflight. Changing the link itself clears both failures.
        // `-print0 | xargs -n 200` batches argv explicitly: KSU busybox find's `{} +`
        // overflows ARG_MAX (`Argument list too long`) and then skips chown entirely,
        // while `|| :` hides the failure so credentials stay root:root 0600 and get
        // moved aside as unreadable on next start. `|| :` also absorbs per-file errors.
        // Never re-own a CLI's per-uid temp dir (e.g. /tmp/claude-0): a root guest refuses a 10186-owned one.
        return "find $roots -name 'claude-*' -prune -o ! -path $tmp -user 0 -print0 2>/dev/null | " +
            "xargs -0 -r -n 200 chown -h $appUid:$appUid 2>/dev/null || :; " +
            "chmod 1777 $tmp 2>/dev/null || :"
    }

    /**
     * Runs [reclaimScript] through `su`. Blocking; only called when the rootfs is actually
     * dirty, so a normal start never waits on an authorization prompt.
     */
    fun reclaim(rootfs: File, appUid: Int, suPath: String, timeoutMs: Long = 30_000L): Boolean {
        val command = listOf(suPath, "-c", reclaimScript(rootfs, appUid))
        return try {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            process.outputStream.close()
            process.inputStream.use { it.readBytes() }
            if (process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.exitValue() == 0
            } else {
                process.destroyForcibly()
                false
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * A root:root 0600 credentials file left by a uid-0 guest can still be renamed without root:
     * rename(2) checks write permission on the parent directory (.dsh, owned by the app uid), not
     * the file owner. Moving it aside keeps the old secrets intact for recovery and lets a fresh
     * app-owned credentials file be created instead of failing EACCES on startup. Returns the
     * backup path when renamed, null when the file is already readable or the rename failed.
     */
    fun moveAsideUnreadableCredentials(file: File): File? {
        if (!file.exists() || file.canRead()) return null
        val parent = file.parentFile ?: return null
        if (!parent.isDirectory) return null
        var backup = File(parent, file.name + ".root-backup")
        if (backup.exists()) backup = File(parent, file.name + ".root-backup-" + System.currentTimeMillis())
        // rename 会保留原 0600/000 权限位；补属主读位，保证备份归当前用户可读且密钥内容不变。
        return if (file.renameTo(backup)) backup.also { it.setReadable(true, true) } else null
    }

    /** [replaced] is false when even the parent directory refused the rename. */
    data class TmpReset(val replaced: Boolean, val stale: File?)

    /**
     * Last resort when [reclaim] cannot run (no `su`, or the prompt was refused).
     *
     * A `1777` `/tmp` blocks deletion of another user's entry, not a rename of the whole
     * directory: `rename(2)` is checked against the parent, and `rootfs` itself is created
     * by the app install. So the app uid can move the root-owned tree aside and build a
     * fresh `/tmp` without any privilege. The stale tree keeps its owner and is only
     * readable by root, so it must be removed by hand (or by a data wipe); the caller
     * reports its path instead of pretending the space came back.
     */
    fun resetTmp(rootfs: File, chmod: Chmod = hostChmod): TmpReset {
        val tmp = File(rootfs, "tmp")
        val stale = File(rootfs, "tmp.rootowned-${System.currentTimeMillis()}")
        val present = java.nio.file.Files.exists(tmp.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        if (present && !tmp.renameTo(stale)) return TmpReset(replaced = false, stale = null)
        if (!tmp.mkdirs() && !tmp.isDirectory) {
            // Put the old tree back rather than leaving the runtime without a /tmp.
            if (stale.exists()) stale.renameTo(tmp)
            return TmpReset(replaced = false, stale = null)
        }
        // A fresh directory is app-owned, so this chmod is expected to work; a failure is
        // reported by [run]'s own /tmp check on the next start.
        chmod.run(tmp, "1777", false)
        return TmpReset(replaced = true, stale = stale.takeIf { it.exists() })
    }

    /** True when [file] is exactly owner rw (0600): a root-owned file then needs no chmod. */
    private fun isMode600(file: File): Boolean = runCatching {
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath(), LinkOption.NOFOLLOW_LINKS)) == "rw-------"
    }.getOrDefault(false)

    fun run(rootfs: File, runtimeVersion: String, chmod: Chmod = hostChmod): Result {
        val failed = mutableListOf<String>()
        // Unconditional: a stale root-owned plugin link breaks the app-side preflight even
        // when the version stamp and pid/tmp probes are all clean (same-version over-install).
        val removedLinks = clearRootOwnedLinks(rootfs)
        // Runtime versions come from the manifest; keep the stamp name filesystem-safe.
        val safeVersion = runtimeVersion.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)
        val stamp = File(rootfs, "var/lib/dsh-app/.selfheal-$safeVersion")
        // A stamp from a previous repair cannot be trusted blindly: the bin tree can lose
        // its executable bits again after the stamp was written (a runtime re-unpack that
        // keeps var/lib/dsh-app, or a copy that drops permission bits). Each entrypoint is
        // one access(X_OK) away, so probe them before letting the stamp suppress the -R.
        val stampUsable = stamp.isFile && entrypoints.none { p ->
            val f = File(rootfs, p)
            f.isFile && !f.canExecute()
        }
        val repaired: Boolean
        if (stampUsable) {
            repaired = false
        } else {
            binDirs.forEach { relative ->
                val dir = File(rootfs, relative)
                if (dir.isDirectory && !chmod.run(dir, "755", true)) failed += relative
            }
            // A failed repair must not stamp itself as done, or the next start would skip.
            if (failed.isEmpty()) {
                runCatching {
                    stamp.parentFile?.mkdirs()
                    stamp.writeText(runtimeVersion)
                }.onFailure { failed += "stamp" }
            }
            repaired = true
        }
        // A uid-0 guest (rootMode) writes the credentials as root:root 0600. Chmod by the
        // app uid then fails EPERM although the mode is already right, which used to trigger
        // an extra `su` repair on every start; only chmod when the mode is actually wrong.
        val credentials = File(rootfs, "root/.dsh/.credentials.yaml")
        if (credentials.isFile && !isMode600(credentials) && !chmod.run(credentials, "600", false)) {
            failed += "credentials"
        }
        val tmp = File(rootfs, "tmp")
        if (tmp.isDirectory && !chmod.run(tmp, "1777", false)) failed += "tmp"
        bindSources.forEach { relative ->
            val dir = File(rootfs, relative)
            if (!dir.isDirectory && !runCatching { dir.mkdirs() }.getOrDefault(false)) {
                failed += relative
                return@forEach
            }
            // mkdirs inherits the process umask (077 → 700); the unpacked originals are
            // world-readable, and a non-app-uid guest may need /dev/shm inside a chroot.
            chmod.run(dir, "755", false)
        }
        return Result(repaired, failed, removedLinks)
    }
}
