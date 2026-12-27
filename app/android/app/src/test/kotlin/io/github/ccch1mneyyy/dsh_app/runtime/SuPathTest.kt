package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the part of the chroot launch that broke on Magisk 30.3+: the su path must never be
 * a single hard-coded file. `/system/bin/su` first serves kernel managers, bare `su` covers
 * Magisk's PATH injection on Android 15+.
 */
class SuPathTest {
    @Test
    fun kernelPathComesFirstThenThePathLookup() {
        val candidates = SuPath.candidates()
        assertEquals("/system/bin/su", candidates.first())
        assertEquals("su", candidates[1])
    }

    @Test
    fun magiskAndKernelManagerLocationsAreSwept() {
        val candidates = SuPath.candidates()
        assertTrue("/product/bin/su" in candidates)
        assertTrue("/debug_ramdisk/su" in candidates)
        assertTrue("/data/adb/ksu/bin/su" in candidates)
        assertTrue("/data/adb/ap/bin/su" in candidates)
    }
}
