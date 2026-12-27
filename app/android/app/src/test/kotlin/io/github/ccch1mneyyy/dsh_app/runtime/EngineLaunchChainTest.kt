package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineLaunchChainTest {
    private fun target(
        chrootWanted: Boolean = true,
        chrootUsableNow: Boolean = true,
        tawcManual: Boolean = false,
        tawcUsable: Boolean = true,
        directManual: Boolean = false,
        linksUsable: Boolean = true,
    ) = DshProcess.resolveLaunchTarget(chrootWanted, chrootUsableNow, tawcManual, tawcUsable, directManual, linksUsable)

    @Test fun freshInstallChainIsChrootThenTawcrootThenProot() {
        assertEquals("chroot", target())
        assertEquals("tawcroot", target(chrootUsableNow = false))
        assertEquals("proot", target(chrootUsableNow = false, tawcUsable = false))
    }

    @Test fun chrootFailedLastTimeStillFallsToTawcrootWithoutManualTawcPref() {
        assertEquals("tawcroot", target(chrootUsableNow = false, tawcManual = false))
    }

    @Test fun manualNonChrootChoicesAreNeverPulledBackToChroot() {
        assertEquals("tawcroot", target(chrootWanted = false, chrootUsableNow = true, tawcManual = true))
        assertEquals("proot", target(chrootWanted = false, chrootUsableNow = true, tawcManual = true, tawcUsable = false))
        assertEquals("proot", target(chrootWanted = false, chrootUsableNow = true))
        assertEquals("direct", target(chrootWanted = false, directManual = true))
    }

    @Test fun hardLinkTidyRequiredFallsToProot() {
        assertEquals("proot", target(linksUsable = false))
    }


    @Test fun unreadableRootCredentialsMoveAsideKeepsBackupWithoutRootRename() {
        val dir = java.nio.file.Files.createTempDirectory("cred-rescue").toFile()
        try {
            val cred = java.io.File(dir, ".credentials.yaml")
            cred.writeText("token: secret")
            cred.setReadable(false, false)
            org.junit.Assume.assumeTrue("runner uid must not bypass file mode", !cred.canRead())
            val backup = io.github.ccch1mneyyy.dsh_app.runtime.RootfsSelfHeal.moveAsideUnreadableCredentials(cred)
            org.junit.Assert.assertNotNull(backup)
            org.junit.Assert.assertFalse(cred.exists())
            org.junit.Assert.assertEquals("token: secret", backup!!.readText())
            // Already readable: no move needed
            val ok = java.io.File(dir, "ok.yaml").apply { writeText("a: b") }
            org.junit.Assert.assertNull(io.github.ccch1mneyyy.dsh_app.runtime.RootfsSelfHeal.moveAsideUnreadableCredentials(ok))
        } finally {
            dir.listFiles()?.forEach { it.setReadable(true, true); it.delete() }
            dir.delete()
        }
    }

    @Test fun preferredChrootStillRequestsCompatibleSelectionWhenChrootUnavailable() {
        assertEquals(true, DshProcess.directSelectionRequested(chrootWanted = true, tawcReady = false, directEngine = false))
        assertEquals(false, DshProcess.directSelectionRequested(chrootWanted = false, tawcReady = false, directEngine = false))
        assertEquals(true, DshProcess.directSelectionRequested(chrootWanted = false, tawcReady = false, directEngine = true))
    }
}
