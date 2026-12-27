package android.content

import java.io.File

class ApplicationInfo(val nativeLibraryDir: String, val uid: Int = 65534)

/**
 * Just enough of `SharedPreferences` for the runtime sources the probe compiles:
 * `SuPath` keeps one cached string there. In memory is enough — the probe never
 * restarts the process the cache lives in.
 */
class SharedPreferences {
    private val values = HashMap<String, String?>()

    fun getString(key: String, fallback: String?): String? = if (values.containsKey(key)) values[key] else fallback

    fun edit(): Editor = Editor(this)

    class Editor internal constructor(private val prefs: SharedPreferences) {
        private val pending = HashMap<String, String?>()

        fun putString(key: String, value: String?): Editor {
            pending[key] = value
            return this
        }

        fun apply() {
            for ((key, value) in pending) prefs.values[key] = value
        }
    }
}

class Context(val filesDir: File) {
    private val preferences = HashMap<String, SharedPreferences>()

    val cacheDir: File = File(filesDir, "cache")
    val applicationInfo = ApplicationInfo(File(filesDir, "lib").path)

    fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        preferences.getOrPut(name) { SharedPreferences() }

    companion object {
        const val MODE_PRIVATE = 0
    }
}
