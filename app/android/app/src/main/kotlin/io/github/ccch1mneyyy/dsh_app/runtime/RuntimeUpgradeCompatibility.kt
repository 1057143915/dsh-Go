package io.github.ccch1mneyyy.dsh_app.runtime

import io.github.ccch1mneyyy.dsh_app.files.GuestFiles
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.json.JSONObject

internal fun checkEngineCompatibility(
    baseDir: File, raw: JSONObject, version: String, abi: String,
    payloadTree: File = File(baseDir, "staging"),
): EngineUpgradeSpec {
    val rootfs = File(baseDir, "rootfs")
    if (Files.isSymbolicLink(rootfs.toPath()) || File(baseDir, "home.carry").exists()) {
        throw RuntimeUpgradeBlocked("legacy_interrupted")
    }
    val next = parseUpgrade(raw)
    val shipped = readRuntimeInfo(payloadTree)
    if (parseUpgrade(shipped) != next || shipped.optString("runtimeVersion") != version) {
        throw RuntimeUpgradeBlocked("manifest")
    }
    val base = if (raw.optInt("schema", 1) == 2) {
        parseBaseCompatibility(raw).also {
            if (parseBaseCompatibility(shipped) != it) throw RuntimeUpgradeBlocked("manifest")
        }
    } else null
    val previous = readRuntimeInfo(rootfs)
    if (File(baseDir, "rootfs.old").exists()) {
        // Legacy activation wrote this marker after restoring home and syncing data,
        // before deleting rootfs.old. A matching marker leaves only retired-tree cleanup.
        val committed = runCatching { File(baseDir, "rootfs.version").readText() }.getOrNull()
        if (committed.isNullOrEmpty() || committed != previous.optString("runtimeVersion")) {
            throw RuntimeUpgradeBlocked("legacy_interrupted")
        }
        File(baseDir, "rootfs.old").deleteRecursivelySafely()
    }
    if (previous.optString("abi") != abi || shipped.optString("abi") != abi ||
        osIdentity(rootfs) != (base?.osRelease ?: osIdentity(payloadTree))) throw RuntimeUpgradeBlocked("base")
    if (previous.has("upgrade")) {
        // [fork] baseId = sha256(abi, base_sha, deb pins, python). The deb pins change on
        // routine system-package updates (ca-certificates/perl), which must not block an
        // engine upgrade. ABI and os-release are checked above; Python and user tools are
        // preserved by EngineUpgrade. Only a new Ubuntu major.minor is a real base change.
        if (!sameBaseRelease(previous.optString("ubuntuVersion"), next.ubuntuVersion)) {
            throw RuntimeUpgradeBlocked("base")
        }
    } else {
        // One-time adoption of old bundles. Do not infer compatibility just
        // from rNN or Node versions. Keep Python and all user pip packages.
        // [fork] A point release (24.04.5 → 24.04.6) keeps the userspace ABI, and a Python
        // patch difference is survivable: EngineUpgrade keeps /opt/python and the user's
        // site-packages, so neither is a reason to refuse adopting the tree.
        if (!sameBaseRelease(previous.optString("ubuntuVersion"), next.ubuntuVersion)) {
            throw RuntimeUpgradeBlocked("base")
        }
    }
    return next
}

/** Both layers have been extracted; verify their shared base identity before the first activation. */
internal fun checkLayeredFirstInstall(tree: File, raw: JSONObject, version: String, abi: String) {
    val shipped = readRuntimeInfo(tree)
    if (parseUpgrade(shipped) != parseUpgrade(raw) || shipped.optString("runtimeVersion") != version) {
        throw RuntimeUpgradeBlocked("manifest")
    }
    val base = parseBaseCompatibility(raw)
    if (parseBaseCompatibility(shipped) != base) throw RuntimeUpgradeBlocked("manifest")
    if (shipped.optString("abi") != abi || osIdentity(tree) != base.osRelease) {
        throw RuntimeUpgradeBlocked("base")
    }
    val pythonMatches = if (base.python3Sha256 != null) matchesPython(tree, base.python3Sha256)
        else !Files.exists(File(tree, "opt/python/bin/python3").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    if (!pythonMatches) throw RuntimeUpgradeBlocked("base")
}

private data class BaseCompatibility(val osRelease: List<String>, val python3Sha256: String?)

/**
 * [fork] 24.04.5 → 24.04.6 keeps the same userspace ABI. Compare only major.minor so a
 * routine Ubuntu point release no longer blocks an engine update; a 24.04 → 26.04 jump
 * still does, because that one really does move libc and the loader.
 */
private fun sameBaseRelease(previous: String, next: String): Boolean {
    fun release(value: String) = value.trim().split('.').take(2).joinToString(".")
    return previous.isBlank() || release(previous) == release(next)
}

private fun parseBaseCompatibility(raw: JSONObject): BaseCompatibility = try {
    val base = raw.getJSONObject("baseCompatibility")
    if (base.getInt("schema") != 1 || !base.has("python3Sha256")) throw RuntimeUpgradeBlocked("manifest")
    val os = base.getJSONObject("osRelease")
    val python = if (base.isNull("python3Sha256")) null else base.getString("python3Sha256")
    if (python != null && !python.matches(Regex("[0-9a-f]{64}"))) throw RuntimeUpgradeBlocked("manifest")
    BaseCompatibility(listOf(os.getString("ID"), os.getString("VERSION_ID")), python)
} catch (_: Exception) {
    throw RuntimeUpgradeBlocked("manifest")
}

private fun readRuntimeInfo(tree: File): JSONObject = try {
    // An existing image may still hold a tawc backup token before any new launch.
    val file = File(tree, "etc/dsh-app/runtime.json").takeIf { it.isFile }
        ?: GuestFiles.resolve(tree, "/etc/dsh-app/runtime.json", PhoneStorage.GUEST_PATH)
        ?: throw RuntimeUpgradeBlocked("manifest")
    JSONObject(file.readText())
} catch (_: Exception) {
    throw RuntimeUpgradeBlocked("manifest")
}

private fun parseUpgrade(json: JSONObject): EngineUpgradeSpec = try {
    val upgrade = json.getJSONObject("upgrade")
    if (upgrade.getInt("schema") != 1) throw RuntimeUpgradeBlocked("manifest")
    val paths = upgrade.getJSONArray("paths")
    EngineUpgradeSpec(upgrade.getString("baseId"), upgrade.getString("ubuntuVersion"),
        List(paths.length()) { paths.getString(it) }).also { it.validate() }
} catch (_: Exception) {
    throw RuntimeUpgradeBlocked("manifest")
}

private fun osIdentity(tree: File): List<String> = try {
    val file = File(tree, "etc/os-release").takeIf { it.isFile }
        ?: io.github.ccch1mneyyy.dsh_app.files.GuestFiles.resolve(
            tree, "/etc/os-release", PhoneStorage.GUEST_PATH,
        )
        ?: throw RuntimeUpgradeBlocked("base")
    val rows = file.readLines()
    listOf("ID", "VERSION_ID").map { key ->
        rows.single { it.startsWith("$key=") }.substringAfter('=').trim().trim('"', '\'')
    }
} catch (_: Exception) {
    throw RuntimeUpgradeBlocked("base")
}

private fun pythonDigest(tree: File): List<Byte> {
    val hash = MessageDigest.getInstance("SHA-256")
    File(tree, "opt/python/bin/python3").inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    return hash.digest().toList()
}

private fun matchesPython(tree: File, expected: String?): Boolean = try {
    expected != null && pythonDigest(tree).joinToString("") { "%02x".format(it) } == expected
} catch (_: Exception) { false }

