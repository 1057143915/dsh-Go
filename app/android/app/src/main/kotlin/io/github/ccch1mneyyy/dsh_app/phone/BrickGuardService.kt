package io.github.ccch1mneyyy.dsh_app.phone

import android.content.Context
import io.github.ccch1mneyyy.dsh_app.runtime.SuPath
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * App 侧运行时支撑：BL 解锁状态探测（读内核直传的 bootconfig / cmdline，不用易被 resetprop 伪装的 getprop）
 * 与 guest `bash` 通过 PhoneBridge 发起的确认卡请求处理。
 */
object BrickGuardService {
    const val RPC_TOOL_NAME = "__brickGuard"

    @Volatile private var cachedBl: Pair<Boolean, String>? = null

    /** Returns (blUnlocked, slotSuffix). Conflicts or unreadable kernel params resolve to locked (fail-closed). */
    @Synchronized
    fun blInfo(context: Context): Pair<Boolean, String> {
        cachedBl?.let { return it }
        val info = readBlInfo(context)
        cachedBl = info
        return info
    }

    private fun readBlInfo(context: Context): Pair<Boolean, String> {
        var bootconfig = runCatching {
            File("/proc/bootconfig").takeIf { it.canRead() }?.readText()
        }.getOrNull()
        var cmdline = runCatching {
            File("/proc/cmdline").takeIf { it.canRead() }?.readText()
        }.getOrNull()
        if (bootconfig == null || cmdline == null) {
            val su = runCatching { SuPath.resolve(context, firstBudgetMs = 8_000L, probeBudgetMs = 3_000L) {} }.getOrNull()
            if (su != null) {
                val text = runCatching {
                    val p = ProcessBuilder(su, "-c", "cat /proc/bootconfig 2>/dev/null; echo __BG_SPLIT__; cat /proc/cmdline 2>/dev/null")
                        .redirectErrorStream(false).start()
                    p.outputStream.close()
                    val out = p.inputStream.bufferedReader().readText()
                    p.waitFor(8, TimeUnit.SECONDS)
                    out
                }.getOrNull()
                if (text != null && text.contains("__BG_SPLIT__")) {
                    val parts = text.split("__BG_SPLIT__", limit = 2)
                    if (bootconfig == null && parts[0].contains("androidboot.")) bootconfig = parts[0]
                    if (cmdline == null && parts.getOrNull(1).orEmpty().isNotBlank()) cmdline = parts[1]
                }
            }
        }

        val entries = mutableMapOf<String, MutableList<String>>()
        fun put(key: String, value: String) {
            val k = if (key.startsWith("androidboot.")) key.removePrefix("androidboot.") else key
            entries.getOrPut(k) { mutableListOf() }.add(value)
        }
        bootconfig?.let { text ->
            val regex = Regex("""([A-Za-z0-9_.-]+)\s*=\s*(?:"([^"]*)"|([^\s"']+))""")
            for (m in regex.findAll(text)) put(m.groupValues[1], m.groupValues[2].ifEmpty { m.groupValues[3] })
        }
        cmdline?.split(Regex("\\s+"))?.forEach { tok ->
            val eq = tok.indexOf('=')
            if (eq > 0) put(tok.substring(0, eq), tok.substring(eq + 1))
        }

        fun vote(key: String, unlockedVals: Set<String>, lockedVals: Set<String>): Boolean? {
            val vals = entries[key] ?: return null
            var saw = false
            for (v in vals) when (v) {
                in unlockedVals -> saw = true
                in lockedVals -> return false
            }
            return if (saw) true else null
        }
        // Priority per spec: vbmeta.device_state > verifiedbootstate > flash.locked. Any conflict -> locked.
        val unlocked = vote("vbmeta.device_state", setOf("unlocked"), setOf("locked"))
            ?: vote("verifiedbootstate", setOf("orange", "yellow"), setOf("green"))
            ?: vote("flash.locked", setOf("0"), setOf("1"))
            ?: false
        val slot = entries["slot_suffix"]?.firstOrNull() ?: ""
        return unlocked to slot
    }

    private fun canonical(p: String): String = runCatching { File(p).canonicalPath }.getOrDefault(p)

    fun env(context: Context, workdir: String? = null, needBl: Boolean = true): BrickGuard.Env {
        // Probing BL can cost a su round-trip; only pay it when the command can touch a block device.
        val (bl, slot) = if (needBl) blInfo(context) else (false to "")
        return BrickGuard.Env(
            blUnlocked = bl,
            slot = slot,
            workdir = workdir,
            partitionExists = { label -> File("/dev/block/by-name/$label").exists() },
            canonicalPath = ::canonical,
        )
    }

    /** Handles internal PhoneBridge RPC ("__brickGuard"): {op:"bl"} or {op:"confirm", title, sentence}. */
    fun handleRpc(context: Context, tasks: PhoneTasks, gate: () -> UserGate?, args: Map<String, Any?>): ToolOutput {
        return try {
            when (args["op"] as? String) {
                "bl" -> {
                    val (bl, slot) = blInfo(context)
                    ToolOutput(Json.write(mapOf("blUnlocked" to bl, "slot" to slot)))
                }
                "confirm" -> {
                    val sentence = (args["sentence"] as? String).orEmpty().take(3800)
                    val title = (args["title"] as? String)?.takeIf { it.isNotBlank() } ?: BrickGuard.CARD_TITLE
                    if (sentence.isBlank()) return ToolOutput(Json.write(mapOf("decision" to "INVALID")), isError = true)
                    // bash 调用不占原生手机操控任务，activeOwner 常为空导致 confirmFor 直接回 STOP；
                    // 复用任务前确认用的 beforeTaskOwner 获取当前有效 owner（刚停止返回 null 则拒弹）。
                    val promptOwner = tasks.activeOwner() ?: tasks.beforeTaskOwner()
                        ?: return ToolOutput(Json.write(mapOf("decision" to "STOP")))
                    val prompt = ConfirmRequest(
                        sentence = sentence,
                        appLabel = null,
                        packageName = null,
                        firstInApp = false,
                        timeoutMs = 120_000L,
                        allowRound = false,
                        owner = promptOwner,
                        title = title,
                    )
                    val decision = try {
                        gate()?.confirm(prompt) ?: Decision.UNAVAILABLE
                    } catch (_: Throwable) {
                        Decision.UNAVAILABLE
                    }
                    ToolOutput(Json.write(mapOf("decision" to decision.name)))
                }
                else -> ToolOutput(Json.write(mapOf("error" to "unknown op")), isError = true)
            }
        } catch (e: Throwable) {
            ToolOutput(Json.write(mapOf("decision" to "UNAVAILABLE")), isError = true)
        }
    }
}
