package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Guards the rootfs permission repair that runs before every launch mode. */
class RootfsSelfHealTest {
    private class Recorder(private val ok: (String) -> Boolean = { true }) : RootfsSelfHeal.Chmod {
        val calls = mutableListOf<Pair<String, String>>() // "mode [-R]" -> file name
        override fun run(target: File, mode: String, recursive: Boolean): Boolean {
            val key = if (recursive) "$mode -R" else mode
            calls += Pair(key, target.name)
            return ok(mode)
        }
    }

    private fun rootfs(): File {
        val root = Files.createTempDirectory("selfheal-root").toFile()
        listOf("bin", "sbin", "usr/bin", "usr/sbin", "usr/local/bin", "usr/local/sbin",
            "opt/node/bin", "etc/init.d", "etc/cron.d", "etc/cron.daily", "etc/cron.hourly",
            "home", "tmp", "root/.dsh", "var/lib/dsh-app", "usr/lib/aarch64-linux-gnu")
            .forEach { File(root, it).mkdirs() }
        File(root, "root/.dsh/.credentials.yaml").writeText("token: x")
        return root
    }

    @Test
    fun firstRunRepairsBinDirsAndStampsTheRuntimeVersion() {
        val chmod = Recorder()
        val result = RootfsSelfHeal.run(rootfs(), "r15-abc_123", chmod)
        assertTrue(result.repaired)
        assertTrue(result.failed.isEmpty())
        assertEquals(11, chmod.calls.count { it.first == "755 -R" })
        assertTrue(chmod.calls.any { it.first == "600" && it.second == ".credentials.yaml" })
        assertTrue(chmod.calls.any { it.first == "1777" && it.second == "tmp" })
    }

    @Test
    fun upgradeWithNewRuntimeVersionRepairsAgain() {
        val root = rootfs()
        // Stamp from the previous runtime that survived the engine upgrade.
        File(root, "var/lib/dsh-app/.selfheal-r15-old").writeText("r15-old")
        val same = Recorder()
        assertFalse(RootfsSelfHeal.run(root, "r15-old", same).repaired)
        assertTrue(same.calls.none { it.first == "755 -R" })

        // New version: the old stamp must not suppress the chmod -R.
        val upgraded = Recorder()
        assertTrue(RootfsSelfHeal.run(root, "r15-new", upgraded).repaired)
        assertEquals(11, upgraded.calls.count { it.first == "755 -R" })
    }

    @Test
    fun failedChmodIsReportedButCheapOnesStillRun() {
        val chmod = Recorder { it != "755" }
        val result = RootfsSelfHeal.run(rootfs(), "r15-x", chmod)
        assertFalse(result.failed.isEmpty())
        assertTrue(result.failed.contains("bin"))
        assertTrue(result.failed.none { it == "credentials" || it == "tmp" })
    }

    @Test
    fun credentialsAlreadyAt600SkipTheChmodThatWouldFailOnARootOwnedFile() {
        val root = rootfs()
        val credentials = File(root, "root/.dsh/.credentials.yaml")
        Files.setPosixFilePermissions(
            credentials.toPath(),
            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
        )
        val chmod = Recorder()
        val result = RootfsSelfHeal.run(root, "r15-abc_123", chmod)
        assertTrue(result.failed.isEmpty())
        assertTrue(chmod.calls.none { it.second == ".credentials.yaml" })
    }

    @Test
    fun reclaimHandsRootOwnedTreesBackToTheAppUid() {
        val root = rootfs()
        val script = RootfsSelfHeal.reclaimScript(root, 10123)
        // -h is required so a root-owned pnpm project-registry symlink has its own
        // ownership changed, not that of its (already app-owned) target.
        assertTrue(script.contains("-user 0 -print0"))
        assertTrue(script.contains("-name 'claude-*' -prune"))
        assertTrue(script.contains("! -path "))
        assertTrue(script.contains("xargs -0 -r -n 200 chown -h 10123:10123"))
        assertFalse(script.contains("{} +"))
        assertTrue(script.contains("chmod 1777 '${root.absolutePath}/tmp'"))
        // Every uid-0 subtree the chroot guest can write is covered ("usr" covers
        // "usr/local" recursively; there is no top-level /local in the rootfs).
        for (dir in listOf("root", "home", "opt", "var", "tmp", "etc", "usr", "sbin", "bin")) {
            assertTrue("missing $dir", script.contains("'${root.absolutePath}/$dir'"))
        }
        // ...but never a bind-mounted Android tree.
        assertFalse(script.contains("/system"))
        assertFalse(script.contains("/apex"))
        // A find warning about a path we did not create must not fail the repair.
        assertTrue(script.endsWith("|| :") || script.contains("|| :;"))
    }

    @Test
    fun staleStampIsIgnoredWhenTheEntrypointLostItsExecBit() {
        val root = rootfs()
        // The stamp survived (var/lib/dsh-app is kept across a runtime re-unpack), but the
        // freshly unpacked entrypoint has no x bit. A temp file is 644, so canExecute is false.
        File(root, "var/lib/dsh-app/.selfheal-r15-old").writeText("r15-old")
        File(root, "usr/local/bin/dsh").writeText("binary")
        val chmod = Recorder()
        val result = RootfsSelfHeal.run(root, "r15-old", chmod)
        assertTrue(result.repaired)
        assertEquals(11, chmod.calls.count { it.first == "755 -R" })
    }

    @Test
    fun stampIsHonoredOnlyWhenTheEntrypointIsExecutable() {
        val root = rootfs()
        File(root, "var/lib/dsh-app/.selfheal-r15-old").writeText("r15-old")
        val dsh = File(root, "usr/local/bin/dsh").apply { writeText("binary") }
        java.nio.file.Files.setPosixFilePermissions(
            dsh.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"),
        )
        val chmod = Recorder()
        assertFalse(RootfsSelfHeal.run(root, "r15-old", chmod).repaired)
        assertTrue(chmod.calls.none { it.first == "755 -R" })
    }

    @Test
    fun aLostExecBitOnNodeOrShellAlsoDefeatsTheStamp() {
        for (broken in listOf("opt/node/bin/node", "usr/bin/env", "bin/sh",
                "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1")) {
            val root = rootfs()
            File(root, "var/lib/dsh-app/.selfheal-r15-old").writeText("r15-old")
            val dsh = File(root, "usr/local/bin/dsh").apply { writeText("binary") }
            File(root, broken).apply { writeText("binary") }
            java.nio.file.Files.setPosixFilePermissions(
                dsh.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"),
            )
            val chmod = Recorder()
            assertTrue("$broken broken must force a re-repair", RootfsSelfHeal.run(root, "r15-old", chmod).repaired)
        }
    }

    @Test
    fun removedBindSourcesAreRecreated() {
        val root = rootfs()
        File(root, "var/lib/dsh-app/empty").deleteRecursively()
        File(root, "var/lib/dsh-app/shm").deleteRecursively()
        val chmod = Recorder()
        val result = RootfsSelfHeal.run(root, "r15-x", chmod)
        assertTrue(result.failed.none { it.startsWith("var/lib/dsh-app/") })
        assertTrue(File(root, "var/lib/dsh-app/empty").isDirectory)
        assertTrue(File(root, "var/lib/dsh-app/shm").isDirectory)
        // Recreated under umask 077 the mkdirs would land at 700; the repair normalizes.
        assertTrue(chmod.calls.any { it.first == "755" && it.second == "empty" })
        assertTrue(chmod.calls.any { it.first == "755" && it.second == "shm" })
    }

    @Test
    fun missingX86LoaderDoesNotTriggerAnythingOnAnArm64Rootfs() {
        val root = rootfs()
        File(root, "var/lib/dsh-app/.selfheal-r15-old").writeText("r15-old")
        val dsh = File(root, "usr/local/bin/dsh").apply { writeText("binary") }
        java.nio.file.Files.setPosixFilePermissions(
            dsh.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"),
        )
        val chmod = Recorder()
        // The x86_64 loader does not exist in an arm64 rootfs and must not force a repair.
        assertFalse(RootfsSelfHeal.run(root, "r15-old", chmod).repaired)
        assertTrue(chmod.calls.none { it.first == "755 -R" })
    }

    @Test
    fun failedRepairDoesNotWriteTheStamp() {
        val root = rootfs()
        val chmod = Recorder { it != "755" }
        RootfsSelfHeal.run(root, "r15-x", chmod)
        assertFalse(File(root, "var/lib/dsh-app/.selfheal-r15-x").exists())
    }

    @Test
    fun reclaimScriptEscapesQuotesInTheRootPath() {
        val parent = Files.createTempDirectory("selfheal-quote").toFile()
        val root = File(parent, "it's").apply { mkdirs() }
        val script = RootfsSelfHeal.reclaimScript(root, 7)
        assertTrue(script.contains("'${parent.absolutePath}/it'\\''s/tmp'"))
    }

    @Test
    fun resetTmpMovesTheOldTreeAsideAndRecreatesA1777Directory() {
        val root = rootfs()
        File(root, "tmp/old.sock").writeText("x")
        val chmod = Recorder()
        val reset = RootfsSelfHeal.resetTmp(root, chmod)
        assertTrue(reset.replaced)
        val stale = reset.stale
        assertTrue("the old tree must be kept, not deleted", stale != null && File(stale, "old.sock").isFile)
        // The old tree is outside the live /tmp, so a stale pid file cannot block a start.
        assertFalse(File(root, "tmp/old.sock").exists())
        assertTrue(File(root, "tmp").isDirectory)
        assertTrue(chmod.calls.any { it.first == "1777" && it.second == "tmp" })
    }

    @Test
    fun resetTmpCreatesAMissingDirectoryWithoutAStaleTree() {
        val root = rootfs()
        File(root, "tmp").deleteRecursively()
        val reset = RootfsSelfHeal.resetTmp(root, Recorder())
        assertTrue(reset.replaced)
        assertEquals(null, reset.stale)
        assertTrue(File(root, "tmp").isDirectory)
    }

    @Test
    fun clearRootOwnedLinksRemovesOnlyRootOwnedSymlinks() {
        val root = rootfs()
        val bin = File(root, "root/.dsh/profiles/web/node_modules/.bin").apply { mkdirs() }
        val projects = File(root, "root/.local/share/pnpm/store/v11/projects").apply { mkdirs() }
        val poisoned = File(bin, "modlens").toPath()
        val good = File(bin, "healthy").toPath()
        val inStore = File(projects, "f3fa").toPath()
        val target = File(bin, "../../target").toPath()
        Files.createSymbolicLink(poisoned, target)
        Files.createSymbolicLink(good, target)
        Files.createSymbolicLink(inStore, target)

        // Runner uid is unreliable (root in CI containers, non-root on hosted), so inject
        // the ownership decision and test only the traversal/selection/delete behaviour.
        val owner = RootfsSelfHeal.RootOwner { it.fileName.toString() in setOf("modlens", "f3fa") }
        val removed = RootfsSelfHeal.clearRootOwnedLinks(root, owner)

        assertEquals(2, removed.size)
        assertTrue(removed.any { it.endsWith("modlens") })
        assertTrue(removed.any { it.endsWith("f3fa") })
        assertFalse(Files.exists(poisoned, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(good, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(inStore, java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun hostRootOwnerChecksTheLinkItselfNotItsTarget() {
        // getOwner() follows links by default; a root-owned link pointing at an app-owned
        // target would be misread as app-owned and never removed. Guarded by setOwner
        // support so it is a no-op on runners without a second user / chown permission.
        val d = Files.createTempDirectory("owner-nofollow")
        val target = d.resolve("target")
        Files.write(target, byteArrayOf())
        try {
            val other = d.fileSystem.userPrincipalLookupService.lookupPrincipalByName("nobody")
            Files.setOwner(target, other)
        } catch (_: Exception) {
            return // cannot change ownership here; the injected test above covers selection
        }
        val link = d.resolve("link")
        Files.createSymbolicLink(link, target)
        // The link is created by the test runner and may itself be the "other" uid on a
        // non-root runner; only assert when the link is genuinely root-owned.
        val linkOwner = Files.getOwner(link, java.nio.file.LinkOption.NOFOLLOW_LINKS).name
        if (linkOwner != "root" && linkOwner != "0") return
        assertTrue(RootfsSelfHeal.hostRootOwner.isRootOwned(link))
    }
}
