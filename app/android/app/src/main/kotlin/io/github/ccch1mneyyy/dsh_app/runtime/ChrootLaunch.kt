package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.os.Process as AndroidProcess
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Experimental launcher: mount --bind the same directories PRoot would expose, chroot into the
 * bundled Ubuntu rootfs as root, then immediately drop to the app's uid before exec'ing dsh.
 *
 * Why the drop matters: PhoneBridge checks SO_PEERCRED against [AndroidProcess.myUid]. A guest
 * left at uid 0 can start the engine but cannot open the phone bridge, so it loses every tool.
 * Root is used only for bind mounts and the chroot(2) call.
 *
 * The launch script keeps a `wait` in the parent shell instead of `exec chroot`, so its EXIT trap
 * umounts every bind when dsh exits (including a SIGTERM from DshProcess.stop). [cleanupScript]
 * is a second line of defence for a forcibly killed parent.
 */
object ChrootLaunch {
    const val MODE = "chroot"
    const val FAILED = "chrootFailed"
    const val UNSUPPORTED = "chrootUnsupported"
    const val NO_SU = "chrootNoSu"
    const val NO_CHROOT = "chrootNoChroot"
    const val NO_SETPRIV = "chrootNoSetpriv"

    /** Android CLI tools wrapped into the guest's /usr/local/bin (see the launch script). */
    private val ANDROID_TOOLS = listOf("am", "pm", "input", "dumpsys", "settings", "cmd", "svc", "getprop", "logcat")

    /** Command and scripts are written under the app's private files dir, mode 0700. */
    data class Plan(
        val argv: List<String>,
        val environment: Map<String, String>,
        val cwd: String,
        val launchScript: File,
        val cleanupScript: File,
        /** pid + starttime of the guest, in the app's private dir (survives a pid-file wipe in rootfs). */
        val guestPidFile: File,
    )

    /** Cached: status() is called often, and a probe must not spawn a shell each time. */
    @Volatile private var commandCache: MutableMap<String, Boolean> = mutableMapOf()

    /** Reasons the option cannot be used on this device; null when available. */
    fun unavailable(rootfs: File): String? = when {
        // `command -v su` only proves that some su is on the app's PATH. It is true on both
        // Magisk 30.3+ (/product/bin) and classic layouts, and it is exactly what makes the
        // option selectable so the first launch may raise the authorization prompt. The
        // launcher must still resolve the real path with SuPath: /system/bin/su alone is
        // only valid for kernel managers.
        !hasCommand("su") -> NO_SU
        !hasCommand("chroot") -> NO_CHROOT
        !File(rootfs, "usr/bin/setpriv").isFile -> NO_SETPRIV
        else -> null
    }

    private fun hasCommand(name: String): Boolean {
        commandCache[name]?.let { return it }
        val found = try {
            val p = ProcessBuilder("/system/bin/sh", "-c", "command -v ${shellQuote(name)} >/dev/null 2>&1")
                .redirectErrorStream(true).start()
            p.inputStream.use { it.readBytes() }
            p.waitFor() == 0
        } catch (_: Exception) {
            false
        }
        commandCache[name] = found
        return found
    }

    /**
     * Turns the prepared (placeholder-expanded) PRoot argv into a su -c script.
     * Directory binds are flat `-o bind`; /dev's own child mounts (devpts at /dev/pts,
     * tmpfs at /dev/shm, binderfs, ...) are bound one at a time, because `--rbind` is
     * not reliable across toybox builds.
     */
    fun prepare(
        rootfs: File,
        scriptDir: File,
        prootArgv: List<String>,
        appUid: Int,
        appPid: Int,
        // Resolved by SuPath: /system/bin/su is absent on Magisk 30.3+ and before KSU authorization.
        suPath: String,
        // Experimental: keep the guest at uid 0 instead of dropping to the app uid.
        // Requires the phone/siwc bridges to authenticate a rooted peer (token/secret),
        // and the exit cleanup to hand root-owned files back to the app uid.
        rootMode: Boolean = false,
    ): Plan {
        require(appUid > 0) { "chroot: app uid must be a normal uid" }
        require(appPid > 0) { "chroot: app pid must be positive" }
        val envAt = prootArgv.indexOf("/usr/bin/env")
        require(envAt > 0 && prootArgv.getOrNull(envAt + 1) == "-i") { "chroot: unsupported launch template" }
        val root = rootfs.canonicalPath
        require(root.length > 1 && root.startsWith("/")) { "chroot: invalid rootfs" }

        val mounted = LinkedHashMap<String, String>() // host -> guest absolute path
        var i = 0
        while (i + 1 < envAt) {
            if (prootArgv[i] == "-b" || prootArgv[i] == "--bind") {
                val value = prootArgv[i + 1]
                val host = value.substringBefore(':')
                val guest = if (value.contains(':')) value.substringAfter(':') else host
                if (host.startsWith(root) || guest == "/dev/null") {
                    i += 2
                    continue
                }
                if (guest == "/dev" || guest == "/proc" || guest == "/sys" ||
                    guest == "/system" || guest == "/apex" || guest == "/sdcard" || guest == "/storage"
                ) {
                    mounted[host] = guest
                }
                i += 2
            } else if (prootArgv[i].startsWith("--bind=")) {
                val value = prootArgv[i].substringAfter('=')
                val host = value.substringBefore(':')
                val guest = if (value.contains(':')) value.substringAfter(':') else host
                if (!host.startsWith(root) && guest in setOf("/dev", "/proc", "/sys", "/system", "/apex", "/sdcard", "/storage")) {
                    mounted[host] = guest
                }
                i++
            } else {
                i++
            }
        }
        // Every guest path must be absolute and inside the rootfs once translated.
        // The guest path is kept so /dev can be handled specially below: its
        // /dev/pts (devpts) and other children are separate mounts on the host.
        val binds = mounted.entries.mapNotNull { (host, guest) ->
            if (!host.startsWith("/") || !guest.startsWith("/")) null
            else Triple(host, guest, root + guest)
        }

        // Keep the guest environment assignments verbatim; insert setpriv before the shell.
        val guestPrefix = prootArgv.subList(envAt + 1, prootArgv.size)
        val shellAt = guestPrefix.indexOf("/bin/sh")
        require(shellAt > 1 && guestPrefix[0] == "-i" && guestPrefix.getOrNull(shellAt + 1) == "-c") { "chroot: no guest shell" }
        val assignments = guestPrefix.subList(1, shellAt)
        val command = guestPrefix.getOrNull(shellAt + 2).orEmpty()
        require(command.isNotEmpty()) { "chroot: empty guest command" }

        // Android grants AID_INET (3003) through a supplemental group; --clear-groups
        // would strip it and make the guest's bind() fail with EACCES. Read the app
        // process's own groups here (inside su -c, /proc/self is the root shell instead).
        // Each package variant has different uids, so nothing is hard-coded.
        val groups = appSupplementalGroups()
        require(groups.isNotEmpty()) { "chroot: cannot read app supplemental groups from /proc/self/status" }
        val groupsArg = "--groups=" + groups.joinToString(",")

        val launch = File(scriptDir, "chroot-launch.sh")
        val cleanup = File(scriptDir, "chroot-cleanup.sh")
        val identity = File(scriptDir, "chroot-identity.sh")
        val guestPid = File(scriptDir, "chroot-guest.pid")
        scriptDir.mkdirs()
        val guestPidQ = shellQuote(guestPid.absolutePath)
        // Only /dev/pts needs its own bind. The host's /dev is a tmpfs, so its plain
        // nodes (/dev/null, /dev/urandom, /dev/binder, ...) arrive with the /dev bind
        // itself. The other /dev submounts (binderfs, cgroup mounts, usb-ffs, ...) are
        // host-side only: no engine process holds an fd on them (phone control uses
        // abstract sockets) and Android commands re-enter the real root via /proc/1/root.
        // Binding just pts saves ~300 ms of fork+exec per start; the devpts fallback
        // below still mounts a fresh instance if the host had none to bind.
        val devChildren = listOf("/dev/pts")
        val devTargets = devChildren.map { root + it }.distinct()

        val mountLines = binds.map { (host, _, target) ->
            val t = shellQuote(target)
            // Flat bind only. /dev's children are handled by devLines, one explicit bind
            // each, because --rbind is not reliable across toybox builds (0.8.6 accepts
            // it, returns 0, and binds a single level).
            // The target directories are created in one mkdir/chmod batch and any stale
            // mounts are detached by the single umount pass before them.
            "mount -o bind ${shellQuote(host)} $t || exit 91\n" +
                // Store the bare path (no quotes): `for m in $mounted` word-splits
                // on spaces, and a literal quote would be passed to umount as part
                // of the path. These rootfs paths contain no spaces.
                "mounted=\"${target} \$mounted\""
        }
        // /dev children, one flat bind each, after /dev itself. A failed child must not
        // abort the launch (only /dev/pts matters, and even that only for the terminal),
        // so these are soft: no exit, but the failure is reported instead of swallowed.
        val devLines = devChildren.map { m ->
            val target = root + m
            val t = shellQuote(target)
            "mount -o bind ${shellQuote(m)} $t 2>/dev/null && mounted=\"${target} \$mounted\" " +
                "|| echo \"[chroot] bind $m failed\" >&2"
        } + listOf(
            // Self-heal. If the bind above failed, or a previous run left an empty devpts
            // behind, /dev/pts has no ptmx node: the guest keeps the /dev/ptmx character
            // device but nothing backs it, and node-pty dies with ENODEV. A fresh devpts
            // instance always restores a usable PTY. Checked unconditionally because a
            // "successful" bind onto a stale mount is exactly the failure mode seen when
            // only the engine is restarted.
            "if [ ! -c ${shellQuote(root + "/dev/pts/ptmx")} ]; then\n" +
                "  umount -l ${shellQuote(root + "/dev/pts")} 2>/dev/null || :\n" +
                "  mount -t devpts -o gid=5,mode=620,ptmxmode=666 devpts ${shellQuote(root + "/dev/pts")} " +
                "2>/dev/null && mounted=\"${root}/dev/pts \$mounted\" || echo '[chroot] devpts fallback failed' >&2\n" +
                "fi",
            // /proc is bound with `|| exit 91`, but a bind onto a stale mount can return 0
            // while the tree is empty; the guest then fails on /proc/self/oom_score_adj.
            // Verify and rebuild it if needed.
            "if [ ! -d ${shellQuote(root + "/proc/self")} ]; then\n" +
                "  umount -l ${shellQuote(root + "/proc")} 2>/dev/null || :\n" +
                "  mount -t proc proc ${shellQuote(root + "/proc")} 2>/dev/null || echo '[chroot] proc fallback failed' >&2\n" +
                "fi",
        )
        // -l: /dev keeps its child mounts busy, so a plain umount fails with EBUSY and
        // leaves the whole subtree (devpts included) behind. Children first, then parents.
        // One umount invocation takes every path in that order (toybox walks the operands
        // and keeps going after a miss), so 40+ forks collapse into one call; the same
        // batching applies to mkdir and chmod. The stock rootfs tar has no
        // system/apex/sdcard/storage entries, and a force-stopped previous run can leave
        // them behind as mode 000, so ensure real, traversable directories exist first.
        val bindTargets = binds.map { it.third }
        val umountAll = (devTargets.asReversed() + binds.asReversed().map { it.third }).distinct()
        val umountOne = "umount -l " + umountAll.joinToString(" ") { shellQuote(it) } + " 2>/dev/null || :"
        val mkdirAll = "mkdir -p " + (bindTargets + devTargets).distinct().joinToString(" ") { shellQuote(it) } + " 2>/dev/null || :"
        val chmodAll = "chmod 755 " + bindTargets.distinct().joinToString(" ") { shellQuote(it) } + " 2>/dev/null || :"
        // The guest runs as the app uid (PhoneBridge authenticates SO_PEERCRED against it),
        // but the stock rootfs has no such account. bash then cannot resolve \u and prints
        // "I have no name!", and Debian's /etc/bash.bashrc probes `groups`, which prints
        // one "cannot find name for group ID" per Android gid. Cosmetic, but it makes every
        // new terminal look broken. Map the uid, the primary gid and the supplemental gids
        // setpriv carries over onto names in the guest's passwd/group before chroot.
        // Idempotent: keyed on the uid, so a reinstall that changes the uid rewrites the line.
        identity.writeText(buildString {
            append("#!/system/bin/sh\n")
            append("# Generated by ChrootLaunch - do not edit.\n")
            append("root=\$1\n")
            append("uid=\$2\n")
            append("gid=\$3\n")
            append("groups=\$4\n")
            append("[ -n \"\$root\" ] && [ -n \"\$uid\" ] || exit 0\n")
            append("[ \"\$uid\" = 0 ] && exit 0\n")
            append("p=\"\$root/etc/passwd\"\n")
            append("g=\"\$root/etc/group\"\n")
            append("[ -f \"\$p\" ] || exit 0\n")
            // passwd: keep exactly one `dsh` line, matching this uid.
            append("if ! cut -d: -f3 \"\$p\" 2>/dev/null | grep -qx \"\$uid\"; then\n")
            append("  tmp=\"\$p.tmp.\$\$\"\n")
            append("  grep -v '^dsh:' \"\$p\" > \"\$tmp\" 2>/dev/null || :\n")
            append("  cat \"\$tmp\" > \"\$p\"\n")
            append("  rm -f \"\$tmp\"\n")
            append("  echo \"dsh:x:\$uid:\$gid:DSH App:/root:/bin/bash\" >> \"\$p\"\n")
            append("fi\n")
            // group: name the primary gid and every supplemental gid; never duplicate one.
            append("add_group() {\n")
            append("  name=\$1\n")
            append("  id=\$2\n")
            append("  [ -n \"\$id\" ] || return 0\n")
            append("  cut -d: -f3 \"\$g\" 2>/dev/null | grep -qx \"\$id\" && return 0\n")
            append("  echo \"\$name:x:\$id:\" >> \"\$g\"\n")
            append("}\n")
            append("if [ -f \"\$g\" ]; then\n")
            append("  add_group dsh \"\$gid\"\n")
            append("  old=\$IFS\n")
            append("  IFS=','\n")
            append("  for x in \$groups; do add_group \"aid_\$x\" \"\$x\"; done\n")
            append("  IFS=\$old\n")
            append("fi\n")
            append("exit 0\n")
        })
        // Layer 2 runs *inside* the guest, before exec dsh, as the dropped app uid:
        // raising oom_score_adj from Magisk's -1000 to 0 is permitted for an
        // unprivileged process and lets the LMK reclaim it if the watchdog fails.
        // Layer 3's pid file is written by the root parent below (with a starttime),
        // in the app's private dir so the rootfs pid-file wipe cannot erase it.
        val guardedCommand = "echo 0 > /proc/self/oom_score_adj 2>/dev/null || :; $command"
        val guardedQuoted = "'" + guardedCommand.replace("'", "'\\''") + "'"
        launch.writeText(buildString {
            append("#!/system/bin/sh\n")
            append("# Generated by ChrootLaunch - do not edit.\n")
            // Layer 1 (watchdog): the app passes its own pid; the script runs in
            // magiskd's session, so it is still alive after the app is killed.
            append("APP_PID=$appPid\n")
            // Record the app's starttime so a reused PID cannot fool the watchdog.
            append("if [ -r /proc/\$APP_PID/stat ]; then\n")
            append("  read -r _as < /proc/\$APP_PID/stat\n")
            append("  _as=\${_as#*) }\n")
            append("  set -- \$_as\n")
            append("  APP_START=\${20}\n")
            append("else\n  APP_START=\"\"\nfi\n")
            append("mounted=\"\"\n")
            // -l is mandatory here too, not just in chroot-cleanup.sh: a plain umount of
            // the recursive /dev bind returns EBUSY and silently leaves all 15 child
            // mounts (binderfs, devpts, usb-ffs, ...) behind. Verified in a throwaway
            // `unshare -m`: plain umount -> exit 1, 15 left; umount -l -> 0 left.
            append("cleanup() { for m in \$mounted; do umount -l \"\$m\" 2>/dev/null || :; done; rm -f $guestPidQ 2>/dev/null || :; }\n")
            append("trap cleanup EXIT INT TERM\n")
            // Unmount leftovers before mounting anything. An engine-only restart reuses
            // the app's mount namespace; if the previous guest was not fully reaped, or
            // its lazy umount had not completed, the old binds are still there. Stacking
            // a new bind on top exposes the stale (often empty) subtree, which is what
            // leaves the guest with /dev/ptmx but no devpts. Children first, then parents.
            // Skip the umount pass entirely on a clean start: no path under the rootfs
            // in the mount table means there is nothing to detach (saves a fork and the
            // toybox walk). Any leftover line means the full ordered umount runs.
            append("if grep -qF ").append(shellQuote("$root/")).append(" /proc/self/mountinfo 2>/dev/null; then\n")
            append("  ").append(umountOne).append("\n")
            append("fi\n")
            append(mkdirAll).append('\n')
            append(chmodAll).append('\n')
            mountLines.forEach { append(it); append('\n') }
            // Must come after the /dev bind: until then $ROOTFS/dev/pts is the rootfs's
            // own empty directory; binding the host's devpts onto it is what gives the
            // guest a working /dev/ptmx. Reversing the order gets overwritten by /dev.
            devLines.forEach { append(it); append('\n') }
            // Runs as root on the host side, before chroot: the guest's passwd/group are
            // plain files inside the rootfs, no chroot round-trip needed.
            append("sh ").append(shellQuote(identity.absolutePath))
            append(' ').append(shellQuote(root))
            append(' ').append(if (rootMode) 0 else appUid).append(' ').append(if (rootMode) 0 else appUid)
            append(' ').append(shellQuote(groups.joinToString(",")))
            append(" || :\n")
            // Android CLI helpers for the guest's Ubuntu shell: its PATH has no
            // /system/bin and Android binaries cannot link against the Ubuntu root (no
            // /linkerconfig, no APEX contents), so each helper re-enters the real
            // Android root via /proc/1/root. Only rootMode (uid 0) has CAP_SYS_CHROOT;
            // the dropped app uid would fail with EPERM. Written here (running as root)
            // so previous root-owned files in usr/local/bin cannot block the write.
            // A version stamp skips the ~150ms rewrite on later starts; bump the stamp
            // name whenever the helper set or body changes, and a stale or missing file
            // rebuilds the whole set.
            if (rootMode) {
                val binDir = root + "/usr/local/bin"
                val stamp = "$binDir/.dsh-android-tools-v1"
                append("if [ -f ").append(shellQuote(stamp)).append(" ]")
                ANDROID_TOOLS.forEach { name ->
                    append(" && [ -x ").append(shellQuote("$binDir/$name")).append(" ]")
                }
                append("; then :\nelse\n")
                append("  mkdir -p ").append(shellQuote(binDir)).append(" 2>/dev/null || :\n")
                append("  _df=0\n")
                ANDROID_TOOLS.forEach { name ->
                    append("  printf '%s\\n' '#!/bin/sh' ")
                        .append(shellQuote("exec /usr/sbin/chroot /proc/1/root /system/bin/$name \"\$@\""))
                        .append(" > ").append(shellQuote("$binDir/$name")).append(" 2>/dev/null && chmod 755 ")
                        .append(shellQuote("$binDir/$name")).append(" || _df=1\n")
                }
                append("  [ \"\$_df\" = 0 ] && : > ").append(shellQuote(stamp)).append(" 2>/dev/null || :\n")
                append("fi\n")
            }
            append("chroot ").append(shellQuote(root))
            append(" /usr/bin/env -i")
            assignments.forEach { a -> append(' '); append(shellQuote(a)) }
            if (!rootMode) append(" /usr/bin/setpriv --reuid=$appUid --regid=$appUid $groupsArg")
            append(" /bin/sh -c ").append(guardedQuoted).append(" &\n")
            append("child=\$!\n")
            // The root shell can also reset the child's oom score after setpriv (belt
            // and braces); the chroot/env/setpriv/sh/exec chain keeps pid == child.
            append("echo 0 > /proc/\$child/oom_score_adj 2>/dev/null || :\n")
            append("if [ -r /proc/\$child/stat ]; then\n")
            append("  read -r _cs < /proc/\$child/stat\n")
            append("  _cs=\${_cs#*) }\n")
            append("  set -- \$_cs\n")
            append("  CHILD_START=\${20}\n")
            append("else\n  CHILD_START=\"\"\nfi\n")
            // Layer 3: publish "pid starttime" for the app's next launch to reap.
            // Written by root so it always succeeds and is never in the rootfs.
            append("echo \"\$child \$CHILD_START\" > $guestPidQ 2>/dev/null || :\n")
            // Poll every 5s. Use the starttime of both pids: a bare /proc/PID check
            // would be fooled by PID reuse after the app dies.
            append("(\n")
            append("  while [ -d /proc/\$APP_PID ]; do\n")
            append("    _live=0\n")
            append("    if [ -r /proc/\$APP_PID/stat ]; then\n")
            append("      read -r _ws < /proc/\$APP_PID/stat\n")
            append("      _ws=\${_ws#*) }\n")
            append("      set -- \$_ws\n")
            append("      [ \"\${20}\" = \"\$APP_START\" ] && _live=1\n")
            append("    fi\n")
            append("    [ \"\$_live\" = 1 ] || break\n")
            append("    sleep 5\n")
            append("  done\n")
            // App gone: only kill the guest if its pid was not reused too.
            append("  if [ -n \"\$CHILD_START\" ] && [ -r /proc/\$child/stat ]; then\n")
            append("    read -r _ck < /proc/\$child/stat\n")
            append("    _ck=\${_ck#*) }\n")
            append("    set -- \$_ck\n")
            append("    [ \"\${20}\" = \"\$CHILD_START\" ] && kill -9 \$child 2>/dev/null || :\n")
            append("  fi\n")
            append("  cleanup\n")
            // Keep the watchdog (and its `sleep` child) off the launch script's stdout/stderr
            // pipes. The app's exit waiter joins those pumps with a 2s timeout before it
            // reports onExit; an orphaned sleep that still held the pipe delayed onExit (and
            // so the queued restart) by up to ~2.4s.
            append(") >/dev/null 2>&1 &\n")
            append("watchdog=\$!\n")
            // Normal stop: reap the watchdog so it cannot linger and fire a stale kill.
            append("wait \$child\n")
            append("code=\$?\n")
            append("kill \$watchdog 2>/dev/null || :\n")
            append("cleanup\n")
            append("exit \$code\n")
        })
        cleanup.writeText(buildString {
            append("#!/system/bin/sh\n")
            // Unmount first: chown -R over a live /system or /apex bind would rewrite
            // the host's files. The guest-owned subtrees never include those mounts.
            append(umountOne).append('\n')
            append("rm -f $guestPidQ 2>/dev/null || :\n")
            if (rootMode) {
                // A uid-0 guest leaves root-owned files behind; the next tawcroot/proot
                // start runs as the app uid and could not write them. Hand them back on exit.
                append("_c_root=").append(shellQuote(root)).append('\n')
                append("for _c_d in root home opt var tmp etc usr sbin bin; do\n")
                // -h matters: without it chown follows pnpm's root-owned project-registry
                // symlinks and changes their target instead of the link, so the link stays
                // unreadable to the app uid and poisons the next tawcroot install / chroot
                // preflight. Change the link itself.
                append("  [ -d \"\$_c_root/\$_c_d\" ] && find \"\$_c_root/\$_c_d\" -name 'claude-*' -prune -o ! -path \"\$_c_root/tmp\" -user 0 -print0 2>/dev/null | ")
                    .append("xargs -0 -r -n 200 chown -h ").append(appUid).append(':').append(appUid)
                    .append(" 2>/dev/null || :\n")
                append("done\n")
            }
        })
        listOf(launch, cleanup, identity).forEach { f ->
            f.setReadable(true, false)
            f.setWritable(true, false)
            f.setExecutable(true, false)
        }
        return Plan(
            argv = listOf(suPath, "-c", "sh ${shellQuote(launch.absolutePath)} $appPid"),
            environment = mapOf(
                "PATH" to "/system/bin:/system/xbin",
                "HOME" to scriptDir.absolutePath,
                "TMPDIR" to scriptDir.absolutePath,
            ),
            cwd = scriptDir.absolutePath,
            launchScript = launch,
            cleanupScript = cleanup,
            guestPidFile = guestPid,
        )
    }

    /**
     * Supplemental groups of the *app* process, read in-process before any su is spawned.
     * Android needs AID_INET (3003) for bind(); clearing groups drops it. Nothing is
     * hard-coded: each package variant (.chroot / .roottest / plain) has different gids.
     * Returns an empty list when /proc cannot be read, which callers treat as unavailable.
     */
    private fun appSupplementalGroups(): List<Int> {
        val line = try {
            File("/proc/self/status").readLines().firstOrNull { it.startsWith("Groups:") }
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        return line.removePrefix("Groups:").trim()
            .split(Regex("\\s+"))
            .mapNotNull { it.toIntOrNull() }
    }

    /** sh-compatible single-quote escaping for paths that may contain spaces. */
    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    // ---- Guest pid tracking -------------------------------------------------------
    // A chroot launch runs through `su`, which forks the guest into magiskd and exits
    // immediately. The Java Process handle therefore dies before the guest does, so no
    // stop/reap path may rely on it. These helpers read the app-private pid file written
    // by the launch script (pid + starttime, PID-reuse safe) and act on the real guest.

    private fun guestPidFile(context: Context): File = File(context.filesDir, "chroot/chroot-guest.pid")

    /**
     * Kill the recorded chroot guest and verify it is really gone. Independent of any
     * Java Process handle: works even after `su` handed off to magiskd and exited.
     *
     * EVERY /proc read, signal and existence check runs inside ONE root shell. The app
     * is untrusted_app and cannot read /proc/<pid>/stat of a process living in magiskd's
     * session — an EACCES there used to be misread as "already gone", so no kill was ever
     * sent and a second engine started on the next launch. The root shell sees all pids.
     * Reads pid+starttime from the app-private file, verifies the starttime (PID-reuse
     * guard), kills, polls /proc until it disappears, force-runs umount cleanup, and only
     * then reports success. Returns true when no guest remains.
     */
    fun killGuest(context: Context, log: (String) -> Unit): Boolean {
        val pidFile = guestPidFile(context)
        val fields = try {
            pidFile.readText().trim().split(Regex("\\s+"))
        } catch (_: Exception) {
            emptyList()
        }
        val pid = fields.getOrNull(0)?.toIntOrNull() ?: return true
        val started = fields.getOrNull(1).orEmpty()
        if (pid <= 0 || pid == AndroidProcess.myPid()) {
            pidFile.delete()
            return true
        }
        val cleanup = File(context.filesDir, "chroot/chroot-cleanup.sh")
        val cleanupCmd = if (cleanup.isFile) "sh ${shellQuote(cleanup.absolutePath)} 2>/dev/null || :" else ":"
        // Reuse the path the launcher resolved. A stop must not sit in a 120 s authorization
        // wait: if nothing is remembered, this build never started the guest.
        val su = SuPath.cached(context) ?: run {
            log("[dsh-app] chroot stop: no remembered su; guest $pid left alone")
            return false
        }
        // Single root script: emits exactly one verdict line "VERDICT:<state>".
        // The app only reads that line — it never inspects /proc itself.
        val script = buildString {
            append("P=$pid\n")
            append("S=").append(shellQuote(started)).append("\n")
            append("cur=''\n")
            append("if [ -r /proc/\$P/stat ]; then\n")
            append("  read -r _s < /proc/\$P/stat\n")
            append("  _s=\${_s#*) }\n")
            append("  set -- \$_s\n")
            append("  cur=\${20}\n") // field 22 = starttime, after dropping comm
            append("fi\n")
            // pid slot empty (never existed / already reaped): nothing to kill, mounts stale.
            append("if [ -z \"\$cur\" ]; then\n")
            append("  echo VERDICT:gone\n")
            append("  ").append(cleanupCmd).append('\n')
            // starttime differs: PID was reused, refuse to signal an innocent process.
            append("elif [ -n \"\$S\" ] && [ \"\$cur\" != \"\$S\" ]; then\n")
            append("  echo VERDICT:reused\n")
            append("  ").append(cleanupCmd).append('\n')
            append("else\n")
            append("  kill -9 \$P 2>/dev/null || :\n")
            append("  i=0\n")
            append("  while [ -d /proc/\$P ] && [ \$i -lt 150 ]; do sleep 0.1; i=\$((i+1)); done\n")
            append("  if [ -d /proc/\$P ]; then\n")
            append("    kill -9 \$P 2>/dev/null || :\n")
            append("    sleep 1\n")
            append("  fi\n")
            // A survived guest still uses the bind mounts: never umount them out from under a
            // live engine. `still` keeps the pid file too, so the next start tries again.
            append("  if [ -d /proc/\$P ]; then\n")
            append("    echo VERDICT:still\n")
            append("  else\n")
            append("    echo VERDICT:killed\n")
            append("    ").append(cleanupCmd).append('\n')
            append("  fi\n")
            append("fi\n")
        }
        var verdict = "su-failed"
        runCatching {
            val c = ProcessBuilder(su, "-c", script)
                .redirectErrorStream(true).start()
            // Wait before reading: `readBytes()` blocks until stdout closes, so a su that never
            // exits (root revoked, a pending Magisk prompt) would hang this worker thread and
            // every queued start/stop behind it. Our output is a few bytes, far below the pipe
            // buffer, so there is no deadlock risk in waiting first.
            if (!c.waitFor(30, TimeUnit.SECONDS)) {
                c.destroyForcibly()
                verdict = "timeout"
            } else {
                val out = c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                verdict = out.lineSequence().firstOrNull { it.startsWith("VERDICT:") }
                    ?.removePrefix("VERDICT:")?.trim() ?: "no-verdict"
            }
        }.onFailure { verdict = "su-failed:${it.message}" }
        val gone = verdict == "gone" || verdict == "killed" || verdict == "reused"
        log("[dsh-app] chroot stop: guest $pid verdict=$verdict")
        // A reused pid is not our guest, but its stale record must still be cleared.
        if (gone) pidFile.delete()
        return gone
    }
}
