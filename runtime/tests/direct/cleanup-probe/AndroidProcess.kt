package android.os

import java.nio.file.Files
import java.nio.file.Path

object Build {
    object VERSION { const val SDK_INT = 36 }

    /** The levels the runtime sources branch on, with their platform values. */
    object VERSION_CODES {
        const val N = 24
        const val O = 26
        const val P = 28
        const val Q = 29
        const val R = 30
        const val S = 31
        const val TIRAMISU = 33
        const val UPSIDE_DOWN_CAKE = 34
    }
}

object Process {
    fun myPid(): Int = ProcessHandle.current().pid().toInt()
    fun myUid(): Int = Files.getAttribute(Path.of("/proc/self"), "unix:uid") as Int
}
