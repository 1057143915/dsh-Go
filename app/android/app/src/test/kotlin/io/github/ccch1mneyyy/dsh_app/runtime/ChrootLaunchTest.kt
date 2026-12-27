package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Guards the mount layout of the chroot launcher. `/dev/pts` is a separate devpts mount on
 * Android; a plain `mount -o bind /dev` left the guest without it, so node-pty could not
 * open `/dev/ptmx` and the terminal never started. `--rbind` is not used: toybox 0.8.6
 * accepts it, returns 0, and binds one level only. Only `/dev/pts` is bound explicitly;
 * the other /dev submounts are host-side only.
 *
 * The launcher also unmounts leftovers before binding, and verifies `/dev/pts` and `/proc`
 * afterwards: an engine-only restart reuses the app's mount namespace, and a stale mount
 * left by the previous guest made the new bind stack on an empty subtree.
 *
 * It also guards the uid mapping: the guest runs as the app uid, which the stock rootfs
 * does not know, so bash printed "I have no name!" and Debian's bashrc `groups` probe
 * failed once per Android gid.
 */
class ChrootLaunchTest {
    private data class Scripts(val launch: String, val cleanup: String, val identity: String)

    private fun planScripts(
        appUid: Int = 10123,
        rootMode: Boolean = false,
    ): Scripts {
        val root = Files.createTempDirectory("chroot-rootfs").toFile()
        val scripts = Files.createTempDirectory("chroot-launch").toFile()
        val argv = listOf(
            "/data/app/lib/libproot.so",
            "--rootfs=" + root.absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "/usr/bin/env", "-i",
            "HOME=/root",
            "/bin/sh", "-c", "exec /usr/local/bin/dsh web",
        )
        val plan = ChrootLaunch.prepare(
            root, scripts, argv, appUid, 4242, "/system/bin/su",
            rootMode = rootMode,
        )
        return Scripts(
            plan.launchScript.readText(),
            plan.cleanupScript.readText(),
            File(scripts, "chroot-identity.sh").readText(),
        )
    }

    @Test
    fun devIsBoundFlatAndItsChildrenExplicitly() {
        val launch = planScripts().launch
        // toybox 0.8.6 accepts --rbind, returns 0 and binds one level only, which left
        // the guest with an empty /dev/pts. Never rely on it.
        assertFalse(launch.contains("--rbind"))
        assertTrue(launch.contains("mount -o bind '/dev' '"))
        assertTrue(launch.contains("mount -o bind '/dev/pts' '"))
        // Only pts is bound under /dev: the host's other /dev submounts (binderfs,
        // cgroups, usb-ffs ...) are not used by the guest and cost ~300 ms per start.
        assertFalse(launch.contains("mount -o bind '/dev/binderfs' '"))
        assertFalse(launch.contains("mount -o bind '/dev/usb-ffs"))
        // Parent before children, or the /dev bind wipes them out.
        assertTrue(
            launch.indexOf("mount -o bind '/dev' '") <
                launch.indexOf("mount -o bind '/dev/pts' '"),
        )
    }

    @Test
    fun devptsIsVerifiedAndRebuiltWhenMissing() {
        // Unconditional, not "only when the host has no /dev/pts": a bind that silently
        // failed, or one stacked on a stale mount, leaves the same empty directory.
        val launch = planScripts().launch
        assertTrue(launch.contains("if [ ! -c '"))
        assertTrue(launch.contains("/dev/pts/ptmx' ]"))
        assertTrue(launch.contains("mount -t devpts -o gid=5,mode=620,ptmxmode=666 devpts"))
    }

    @Test
    fun procIsVerifiedAndRebuiltWhenEmpty() {
        val launch = planScripts().launch
        assertTrue(launch.contains("if [ ! -d '"))
        assertTrue(launch.contains("/proc/self' ]"))
        assertTrue(launch.contains("mount -t proc proc"))
    }

    @Test
    fun leftoversAreUnmountedBeforeTheFirstBind() {
        val launch = planScripts().launch
        val firstUmount = launch.indexOf("umount -l '")
        val firstBind = launch.indexOf("mount -o bind '/dev' '")
        assertTrue("pre-clean must run", firstUmount > 0)
        assertTrue("pre-clean must precede the first bind", firstUmount < firstBind)
    }

    @Test
    fun bindFailuresAreReportedInsteadOfSwallowed() {
        val launch = planScripts().launch
        assertTrue(launch.contains("echo \"[chroot] bind /dev/pts failed\" >&2"))
        assertTrue(launch.contains("[chroot] devpts fallback failed"))
    }

    @Test
    fun devChildrenAreUnmountedBeforeDev() {
        val cleanup = planScripts().cleanup
        val ptsAt = cleanup.indexOf("/dev/pts'")
        val devAt = cleanup.indexOf("/dev'")
        assertTrue("devpts unmount present", ptsAt > 0)
        assertTrue("dev unmount present", devAt > 0)
        assertTrue("children must be unmounted first", ptsAt < devAt)
    }

    @Test
    fun otherRootsStayPlainBinds() {
        val launch = planScripts().launch
        assertTrue(launch.contains("mount -o bind '/proc'"))
        assertTrue(launch.contains("mount -o bind '/sys'"))
    }

    @Test
    fun everyUnmountIsLazyIncludingTheExitTrap() {
        val scripts = planScripts()
        // Scan the whole text, not only lines that start with "umount": the EXIT trap
        // keeps its umount inside a one-line for-loop body, which the old line-prefix
        // check skipped. A plain umount of a bind with children returns EBUSY and leaves
        // them behind, so a crashed or signalled launch would leak them.
        val bareUmount = Regex("""umount\s+(?!-l\s)""")
        assertFalse("launch has a bare umount", bareUmount.containsMatchIn(scripts.launch))
        assertFalse("cleanup has a bare umount", bareUmount.containsMatchIn(scripts.cleanup))
        assertTrue(scripts.launch.contains("umount -l \"\$m\""))
    }

    @Test
    fun identityIsMappedBeforeTheGuestStarts() {
        val launch = planScripts(appUid = 10123).launch
        val identityAt = launch.indexOf("chroot-identity.sh")
        val chrootAt = launch.indexOf("chroot '")
        assertTrue("identity script must be invoked", identityAt > 0)
        assertTrue("identity script must run before chroot", identityAt < chrootAt)
        assertTrue("uid is passed twice (uid + gid)", launch.contains(" 10123 10123 "))
    }

    @Test
    fun identityScriptIsKeyedOnTheUidAndNamesEveryGroup() {
        val identity = planScripts().identity
        // Rewrites only when this uid has no account yet, so a restart is a no-op.
        assertTrue(identity.contains("cut -d: -f3 \"\$p\" 2>/dev/null | grep -qx \"\$uid\""))
        assertTrue(identity.contains("grep -v '^dsh:'"))
        assertTrue(identity.contains("echo \"dsh:x:\$uid:\$gid:DSH App:/root:/bin/bash\" >> \"\$p\""))
        // Supplemental Android gids (3003 inet, 1077, ...) get a name so `groups` is quiet.
        assertTrue(identity.contains("IFS=','"))
        assertTrue(identity.contains("for x in \$groups; do add_group \"aid_\$x\" \"\$x\"; done"))
        // Never used as root: proot keeps uid 0 and needs no mapping.
        assertTrue(identity.contains("[ \"\$uid\" = 0 ] && exit 0"))
    }

    @Test
    fun everyGeneratedScriptIsExecutable() {
        val scripts = Files.createTempDirectory("chroot-perm").toFile()
        val root = Files.createTempDirectory("chroot-rootfs").toFile()
        val argv = listOf("/lib/libproot.so", "--rootfs=" + root.absolutePath, "/usr/bin/env", "-i",
            "HOME=/root", "/bin/sh", "-c", "exec dsh web")
        val plan = ChrootLaunch.prepare(root, scripts, argv, 10123, 4242, "/system/bin/su")
        listOf(plan.launchScript, plan.cleanupScript, File(scripts, "chroot-identity.sh"))
            .forEach { assertEquals(it.name, true, it.canExecute()) }
    }

    @Test
    fun defaultLaunchDropsToTheAppUid() {
        val launch = planScripts().launch
        assertTrue(launch.contains("/usr/bin/setpriv --reuid=10123 --regid=10123"))
    }

    @Test
    fun rootModeKeepsUidZeroAndRestoresOwnershipOnExit() {
        val s = planScripts(rootMode = true)
        assertFalse(s.launch.contains("/usr/bin/setpriv"))
        assertTrue(s.identity.contains("\"0\" = 0") || s.launch.contains(" 0 0 "))
        // Root-owned files must go back to the app uid or the next tawcroot start breaks.
        assertTrue(s.cleanup.contains("-user 0 -print0"))
        assertTrue(s.cleanup.contains("-name 'claude-*' -prune"))
        assertTrue(s.cleanup.contains("! -path "))
        assertTrue(s.cleanup.contains("xargs -0 -r -n 200 chown -h 10123:10123"))
        assertFalse(s.cleanup.contains("{} +"))
    }

    @Test
    fun androidCliWrappersReenterTheRealAndroidRoot() {
        val s = planScripts(rootMode = true)
        // The guest's Ubuntu root has no /linkerconfig and no APEX contents, so Android
        // binaries only run after chrooting to the real Android root via /proc/1/root.
        for (name in listOf("am", "pm", "input", "dumpsys", "settings", "cmd", "svc", "getprop", "logcat")) {
            assertTrue(s.launch.contains("/usr/local/bin/$name'"))
            assertTrue(s.launch.contains("exec /usr/sbin/chroot /proc/1/root /system/bin/$name"))
        }
        // Written before the guest chroot so the first shell already has them.
        assertTrue(s.launch.indexOf("/usr/local/bin/am'") < s.launch.indexOf("chroot '"))
        // Only rootMode can chroot to /proc/1/root; the dropped app uid has no CAP_SYS_CHROOT.
        assertFalse(planScripts(rootMode = false).launch.contains("/usr/local/bin/am'"))
        // A version stamp lets later starts skip the rewrite, while a stale file rebuilds.
        assertTrue(s.launch.contains(".dsh-android-tools-v1"))
        assertTrue(s.launch.contains("[ -f '"))
    }

    @Test
    fun watchdogKeepsOffTheLaunchPipes() {
        // The watchdog's sleep child inherits stdout/stderr; if it outlives the launch
        // script it holds the pipes open past p.waitFor(), the exit waiter's out.join(2000)
        // burns its full timeout, and the queued restart starts ~2s late.
        val launch = planScripts().launch
        assertTrue(launch.contains(") >/dev/null 2>&1 &"))
    }
}
