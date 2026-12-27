package io.github.ccch1mneyyy.dsh_app.phone

import java.io.File

/**
 * 防变砖护栏：只约束 AI 的 `bash` 与 `android_shell` 两个工具，用户在 App Root 终端手动敲的命令不经过这里。
 * 纯判定 [decide] 不执行任何命令；硬拒直接不弹卡返回拒绝原因，W1 确认卡复用现有 [ConfirmRequest]。
 */
object BrickGuard {
    const val CARD_TITLE = "DSH Go · 风险修改确认"
    const val HARD_TEST_DIR = "/data/adb/modules/硬拦测试"
    const val WARN_TEST_DIR = "/data/adb/modules/W1测试"
    private const val PROC1_ROOT = "/proc/1/root"

    val W1_PARTITIONS = listOf("boot", "init_boot", "vendor_boot", "dtbo", "vbmeta", "vbmeta_system", "recovery")

    private val DEVICE_PREFIXES = listOf("/dev/block", "/dev/by-name/", "/dev/disk/")
    private val DEVICE_REGEX = Regex("^/dev/(dm-\\d+|sd[a-z]\\d*(p\\d+)?|mmcblk\\d+(p\\d+)?|loop\\d+)$")
    private val FORMAT_TOOLS = setOf("mke2fs", "wipefs", "shred", "blkdiscard", "flash_erase", "nandwrite")
    private val PART_TABLE_TOOLS = setOf("sgdisk", "fdisk", "sfdisk", "gdisk", "parted")
    private val READ_CMDS = setOf(
        "ls", "cat", "stat", "readlink", "grep", "egrep", "fgrep", "wc", "head", "tail", "file",
        "du", "df", "md5sum", "sha256sum", "realpath", "test", "[", "basename", "dirname",
        "echo", "printf", "pwd", "id", "true", "false",
    )
    private val G3_FILES = setOf(
        "/data/system/packages.xml",
        "/data/system/packages.list",
        "/data/system/locksettings.db",
        "/data/system/locksettings.db-wal",
        "/data/system/locksettings.db-shm",
        "/data/adb/ksud",
        "/data/adb/magisk.db",
        "/data/adb/ksu/.allowlist",
        "/system/bin/init",
        "/system/bin/linker64",
    )
    private val G3_DIRS = listOf(
        "/metadata",
        "/data/property",
        "/data/adb/magisk",
        "/data/adb/ksu/bin",
        "/data/adb/ap/bin",
        "/efs",
        "/persist",
        "/mnt/vendor/persist",
        "/data/misc",
    )
    private val G3_ANCESTORS: Set<String> by lazy {
        val out = HashSet<String>()
        for (p in G3_FILES + G3_DIRS) {
            var cur = p.substringBeforeLast('/', "")
            while (cur.isNotEmpty()) {
                out.add(cur)
                cur = cur.substringBeforeLast('/', "")
            }
        }
        out
    }
    private val SPBLOB_REGEX = Regex("^/data/system(_de/[^/]+)?/spblob(/.*)?$")
    private val PROTECTED_MOUNTS = setOf("/", "/system", "/vendor", "/product", "/apex", "/data", "/metadata", "/data/adb")

    private const val UNRESOLVED_MSG = "【已拦截·无法判定写入目标】命令用变量或命令替换隐藏了写入路径，无法确认是否触碰受保护路径，请改用字面路径重试。"
    /**
     * BL state is needed by exactly one decision: writing one of the [W1_PARTITIONS] (the card asks
     * "unlocked? then confirm"). Every other write is refused outright and reads always pass, so
     * probing root/bootconfig for them would only add latency. Variable values are expanded first so
     * `P=boot; dd of=/dev/block/by-name/$P` still counts.
     */
    fun needsBlState(command: String): Boolean {
        if (command.isBlank()) return false
        val segs = lex(command)
        val vars = collectAssignments(segs)
        for (seg in segs) {
            for (target in writeTargets(seg, vars)) {
                if (partitionLabelOf(target) != null) return true
            }
        }
        return false
    }

    /** Raw write targets of one segment (dd of=, redirection, tee/cp/mkfs/partx/... arguments). */
    private fun writeTargets(seg: Seg, vars: Map<String, String>): List<String> {
        val out = ArrayList<String>()
        for (r in seg.redirects) expand(r, vars)?.let { out.add(it) }
        val ta = toolAndArgs(seg.tokens) ?: return out
        val (cmd, args) = ta
        val pos = positionalArgs(args)
        when {
            // Exactly the targets verdictForPath() checks with allowW1=true (the only ones that can
            // produce a W1 Confirm card); format/part-table tools are hard-blocked regardless of BL.
            cmd == "dd" -> args.filter { it.startsWith("of=") }.forEach { expand(it.removePrefix("of="), vars)?.let(out::add) }
            cmd == "tee" -> positionalArgs(args, emptySet()).forEach { expand(it, vars)?.let(out::add) }
            cmd == "cp" -> pos.lastOrNull()?.let { expand(it, vars)?.let(out::add) }
        }
        return out
    }

    private const val G1_MSG = "【已拦截·防变砖】禁止 AI 向块设备或分区表执行写入/擦除/格式化操作。如确需执行，请本人在 App 的 Root 终端中手动输入。"
    private const val BL_LOCKED_MSG = "【已拦截·锁定 BL 禁写分区】当前设备 bootloader 处于锁定状态（或无法确认已解锁），在此状态下刷写分区镜像会触发 AVB 校验失败导致无法开机，禁止使用 AI 写入任何块设备分区（含 boot/init_boot 等）。如需刷写，请由本人按官方流程在电脑 fastboot 下操作，或在 App 的 Root 终端手动执行。"
    private const val G3_MSG = "【已拦截·防变砖】禁止 AI 写入或删除系统关键配置、锁屏密码库、校准分区或 Root 核心文件。如确需修改，请本人在 Root 终端手动操作（建议先备份）。"
    private const val G4_MSG = "【已拦截·防变砖】禁止 AI 卸载核心系统挂载点、覆盖挂载或重挂为可写。如确需执行，请本人在 Root 终端手动输入。"
    private const val G5_MSG = "【已拦截·防变砖】禁止 AI 一次性清空整个 /data/adb/modules 模块目录（可能导致进系统崩溃或功能全失）。可单独操作某个具体模块；如确需整体清空，请本人在 Root 终端手动执行并先备份。"
    private const val HARD_FOLDER_MSG = "【已拦截·防变砖】专用硬拦测试目录禁止 AI 写入、创建或删除（命中硬拦测试规则）。只读 ls/cat 不受影响；如需删除请本人在 Root 终端手动操作。"
    private val RECOVERY_NOTE = "（救砖提示：若刷写后异常，可在电脑进 bootloader 的 fastboot 模式刷回与你当前系统版本一致的官方 OTA 包提取镜像。）"

    class Env(
        val blUnlocked: Boolean = false,
        val slot: String = "",
        val workdir: String? = null,
        val partitionExists: (String) -> Boolean = { label -> File("/dev/block/by-name/$label").exists() },
        val canonicalPath: (String) -> String = { p ->
            runCatching { File(p).canonicalPath }.getOrDefault(p)
        },
    )

    sealed interface Verdict {
        data object Allow : Verdict
        data class Block(val message: String) : Verdict
        data class Confirm(val title: String, val sentence: String, val postNote: String) : Verdict
    }

    private class Seg(val tokens: MutableList<String>, val redirects: MutableList<String>)

    /** Splits shell command outside quotes into segments with tokens and redirection targets. */
    private fun lex(command: String): List<Seg> {
        val out = mutableListOf<Seg>()
        var seg = Seg(mutableListOf(), mutableListOf())
        val cur = StringBuilder()
        var inWord = false
        var quote: Char? = null
        val heredocs = mutableListOf<String>()

        fun flushWord() {
            if (inWord) { seg.tokens.add(cur.toString()); cur.setLength(0); inWord = false }
        }
        fun flushSeg() {
            flushWord()
            if (seg.tokens.isNotEmpty() || seg.redirects.isNotEmpty()) out.add(seg)
            seg = Seg(mutableListOf(), mutableListOf())
        }

        var i = 0
        // Non-shell interpreters read heredoc bodies as data, never as shell syntax; sh/bash stay scanned.
        fun skipHeredocs() {
            val pending = heredocs.toList()
            heredocs.clear()
            for (delim in pending) {
                while (i < command.length) {
                    val end = command.indexOf('\n', i)
                    val stop = if (end < 0) command.length else end
                    val line = command.substring(i, stop).trim()
                    i = if (end < 0) command.length else end + 1
                    if (line == delim || end < 0) break
                }
            }
        }
        while (i < command.length) {
            val c = command[i]
            if (quote == '\'') {
                if (c == '\'') quote = null else cur.append(c)
                i++
                continue
            }
            if (quote == '"') {
                when {
                    c == '"' -> quote = null
                    c == '\\' && i + 1 < command.length -> { cur.append(command[i + 1]); i++ }
                    else -> cur.append(c)
                }
                i++
                continue
            }
            if (c == '\n' && heredocs.isNotEmpty()) {
                flushSeg()
                i++
                skipHeredocs()
                continue
            }
            when {
                c == '\'' || c == '"' -> { quote = c; inWord = true; i++ }
                c == '\\' && i + 1 < command.length -> { cur.append(command[i + 1]); inWord = true; i += 2 }
                c == ' ' || c == '\t' || c == '\r' -> { flushWord(); i++ }
                c == '>' || c == '<' -> {
                    val redirect = c == '>'
                    // Strip leading fd digit or & from cur ("2>", "&>") before flushing; fd dup (2>&1) has no file target.
                    val tail = cur.toString()
                    if (tail.all { it.isDigit() } && cur.isNotEmpty()) { cur.setLength(0); inWord = false }
                    flushWord()
                    i++
                    if (redirect) {
                        while (i < command.length && command[i] == '>') i++
                        if (i < command.length && command[i] == '&') { i++ } else {
                            val target = readWord(command, i)
                            seg.redirects.add(target.first)
                            i = target.second
                        }
                    } else {
                        if (i < command.length && command[i] == '<') i++
                        val first = seg.tokens.firstOrNull()?.substringAfterLast('/') ?: ""
                        if (first != "sh" && first != "bash" && first != "dash" && first != "zsh" && first != "ksh") {
                            val dw = readWord(command, i)
                            if (dw.first.isNotEmpty()) heredocs.add(dw.first)
                            i = dw.second
                        } else {
                            i = readWord(command, i).second
                        }
                    }
                }
                c == ';' || c == '\n' || c == '|' || c == '&' || c == '(' || c == ')' || c == '`' -> {
                    flushSeg()
                    i++
                }
                else -> { cur.append(c); inWord = true; i++ }
            }
        }
        flushSeg()
        return out
    }

    private fun readWord(s: String, start: Int): Pair<String, Int> {
        var i = start
        while (i < s.length && (s[i] == ' ' || s[i] == '\t')) i++
        val sb = StringBuilder()
        var quote: Char? = null
        while (i < s.length) {
            val c = s[i]
            if (quote != null) {
                if (c == quote) quote = null else sb.append(c)
                i++
                continue
            }
            if (c == '\'' || c == '"') { quote = c; i++; continue }
            if (c == ' ' || c == '\t' || c == ';' || c == '|' || c == '&' || c == '>' || c == '\n') break
            sb.append(c)
            i++
        }
        return sb.toString() to i
    }

    /** Normalize /proc/1/root alias and lexical . / .. segments; keep a trailing glob for G5 matching. */
    private fun normalizeFs(raw: String, workdir: String?): String {
        var p = raw.trim()
        if (p == PROC1_ROOT) p = "/"
        else if (p.startsWith("$PROC1_ROOT/")) p = p.removePrefix(PROC1_ROOT)
        if (!p.startsWith("/") && workdir != null) p = workdir.trimEnd('/') + "/" + p
        val parts = ArrayList<String>()
        for (part in p.split('/')) {
            if (part.isEmpty() || part == ".") continue
            if (part == "..") { if (parts.isNotEmpty()) parts.removeAt(parts.size - 1) } else parts.add(part)
        }
        return "/" + parts.joinToString("/")
    }

    private fun canonicalNorm(p: String, env: Env): String {
        val c = runCatching { env.canonicalPath(p) }.getOrDefault(p)
        return normalizeFs(c, null)
    }

    private fun isDevicePath(raw: String, env: Env): Boolean {
        val p = canonicalNorm(raw, env)
        if (DEVICE_PREFIXES.any { p == it || p.startsWith(if (it.endsWith('/')) it else "$it/") || (it == "/dev/block" && p == "/dev/block") }) return true
        return DEVICE_REGEX.matches(p) || p.startsWith("/dev/mapper/")
    }

    private fun isProtectedG3(p: String): Boolean {
        if (G3_FILES.contains(p) || SPBLOB_REGEX.matches(p)) return true
        if (G3_FILES.any { p.startsWith(it) && p.removePrefix(it).all { ch -> ch == '*' || ch == '?' || ch == '[' || ch == ']' } }) return true
        return G3_DIRS.any { p == it || p.startsWith("$it/") }
    }

    private fun positionalArgs(args: List<String>, valueOpts: Set<String> = setOf("-o", "-t", "-n")): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a.startsWith("-") && a.length > 1) {
                if (valueOpts.contains(a) && i + 1 < args.size) i++
                i++
                continue
            }
            out.add(a)
            i++
        }
        return out
    }

    private fun partitionLabelOf(raw: String): String? {
        val norm = raw.replace(PROC1_ROOT, "")
        for (marker in listOf("/by-name/", "/by-partlabel/")) {
            val idx = norm.indexOf(marker)
            if (idx >= 0) {
                val rest = norm.substring(idx + marker.length)
                val label = rest.substringBefore('/')
                val base = label.removeSuffix("_a").removeSuffix("_b")
                if (base in W1_PARTITIONS) return label
            }
        }
        return null
    }

    private fun w1Confirm(label: String, command: String, env: Env): Verdict.Confirm {
        val partName = label.removeSuffix("_a").removeSuffix("_b")
        val slotInfo = env.slot.ifEmpty { "默认槽位" }
        val sentence = "操作类型：向 ${partName} 分区写入/刷入数据（会覆盖该分区原有内容）\n" +
            "目标分区：$partName（$label，当前槽位 $slotInfo）\n" +
            "刷错可能不开机，可用电脑进 fastboot 刷回官方同版本 OTA 包镜像救回。\n" +
            "确认执行此命令（仅允许本条）：\n$command"
        return Verdict.Confirm(CARD_TITLE, sentence, RECOVERY_NOTE)
    }

    fun decide(command: String, env: Env, depth: Int = 0): Verdict {
        if (command.isBlank()) return Verdict.Allow
        val segs = lex(command)
        val vars = collectAssignments(segs)
        val actionDesc = describeActions(segs)
        val verdicts = ArrayList<Verdict>()
        for (seg in segs) {
            evalSegment(seg, command, env, vars, actionDesc)?.let { verdicts.add(it) }
            if (depth < 3) {
                val ta = toolAndArgs(seg.tokens) ?: continue
                val (cmd, args) = ta
                if (cmd in setOf("su", "sh", "bash", "toybox")) {
                    val cIdx = args.indexOf("-c")
                    if (cIdx >= 0 && cIdx + 1 < args.size) {
                        val inner = args[cIdx + 1]
                        if (inner.isNotBlank()) {
                            val v = decide(inner, env, depth + 1)
                            if (v !is Verdict.Allow) verdicts.add(v)
                        }
                    }
                }
            }
        }
        verdicts.firstOrNull { it is Verdict.Block }?.let { return it }
        verdicts.firstOrNull { it is Verdict.Confirm }?.let { return it }
        return Verdict.Allow
    }

    /** Simple same-command assignments (NAME=value / NAME='value' / NAME="value"); last write wins. */
    private fun collectAssignments(segs: List<Seg>): Map<String, String> {
        val out = HashMap<String, String>()
        val assign = Regex("^([A-Za-z_][A-Za-z0-9_]*)=(.*)$", RegexOption.DOT_MATCHES_ALL)
        for (seg in segs) {
            for (tok in seg.tokens) {
                val m = assign.matchEntire(tok) ?: continue
                out[m.groupValues[1]] = m.groupValues[2]
            }
        }
        return out
    }

    /**
     * Expands `$NAME` / `${NAME}` from [vars]. Returns null when anything cannot be resolved
     * (undefined variable, `$(...)`, backticks): a write target hidden like that is refused rather
     * than guessed, so a variable can never be used to slip past a protected path.
     */
    private fun expand(text: String, vars: Map<String, String>): String? {
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '`') return null
            if (c == '$') {
                if (i + 1 < text.length && text[i + 1] == '(') return null
                if (i + 1 < text.length && text[i + 1] == '{') {
                    val end = text.indexOf('}', i + 2)
                    if (end < 0) return null
                    val name = text.substring(i + 2, end)
                    sb.append(vars[name] ?: return null)
                    i = end + 1
                    continue
                }
                if (i + 1 < text.length && (text[i + 1].isLetter() || text[i + 1] == '_')) {
                    var j = i + 1
                    while (j < text.length && (text[j].isLetterOrDigit() || text[j] == '_')) j++
                    sb.append(vars[text.substring(i + 1, j)] ?: return null)
                    i = j
                    continue
                }
                return null
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    private fun toolAndArgs(tokens: List<String>): Pair<String, List<String>>? {
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            when {
                t.startsWith("-") && i == 0 && t == "-" -> i++
                t.matches(Regex("^[A-Za-z_][A-Za-z0-9_]*=.*")) -> i++
                t == "env" -> {
                    i++
                    while (i < tokens.size && (tokens[i].startsWith("-") || tokens[i].matches(Regex("^[A-Za-z_][A-Za-z0-9_]*=.*")))) i++
                }
                t == "sudo" || t == "busybox" || t == "command" || t == "nohup" || t == "exec" || t == "time" -> {
                    val w = t
                    i++
                    if (w == "sudo") while (i < tokens.size && tokens[i].startsWith("-")) i++
                }
                else -> break
            }
        }
        if (i >= tokens.size) return null
        return tokens[i].substringAfterLast('/') to tokens.drop(i + 1)
    }

    private fun insideDir(path: String, dir: String): Boolean = path == dir || path.startsWith("$dir/")

    private fun hitsHardTestDir(n: String): Boolean {
        if (insideDir(n, HARD_TEST_DIR)) return true
        val prefix = "/data/adb/modules/"
        if (!n.startsWith(prefix)) return false
        val seg0 = n.removePrefix(prefix).substringBefore('/')
        if (!seg0.contains('*') && !seg0.contains('?')) return false
        val sb = StringBuilder("^")
        for (ch in seg0) {
            when (ch) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                else -> sb.append(Regex.escape(ch.toString()))
            }
        }
        sb.append('$')
        return Regex(sb.toString()).matches(HARD_TEST_DIR.substringAfterLast('/'))
    }

    private fun isActionableRedirect(r: String): Boolean =
        r.isNotEmpty() && r != "/dev/null" && !r.all { it.isDigit() }

    private fun describeActions(segs: List<Seg>): String {
        val labels = LinkedHashSet<String>()
        for (seg in segs) {
            if (seg.redirects.any(::isActionableRedirect)) labels.add("新建或写入文件")
            val ta = toolAndArgs(seg.tokens) ?: continue
            val (cmd, args) = ta
            when {
                cmd == "rm" || cmd == "rmdir" || cmd == "unlink" -> labels.add("删除文件或目录")
                cmd == "find" && args.contains("-delete") -> labels.add("删除文件或目录")
                cmd == "touch" -> labels.add("新建文件或更新文件时间")
                cmd == "tee" || cmd == "cp" || cmd == "install" -> labels.add("写入或覆盖文件")
                cmd == "dd" && args.any { it.startsWith("of=") } -> labels.add("用 dd 写入或刷入数据")
                cmd == "mv" -> labels.add("移动或重命名文件")
                cmd == "chmod" || cmd == "chown" || cmd == "chgrp" || cmd == "chattr" -> labels.add("修改权限或属主")
                cmd == "truncate" || cmd == "shred" -> labels.add("截断或清除文件内容")
                cmd == "mkdir" -> labels.add("新建目录")
                cmd == "ln" -> labels.add("创建链接")
                cmd == "sed" && args.any { it == "-i" || it.startsWith("-i") } -> labels.add("原地修改文件内容")
            }
        }
        return if (labels.isEmpty()) "修改文件或目录（写入/变更操作）" else labels.joinToString("、")
    }

    private fun evalSegment(seg: Seg, rawCommand: String, env: Env, vars: Map<String, String>, actionDesc: String): Verdict? {
        val results = ArrayList<Verdict>()
        fun verdictForPath(rawPath: String, allowW1: Boolean, formatTool: Boolean = false): Verdict? {
            val path = expand(rawPath, vars) ?: return Verdict.Block(UNRESOLVED_MSG)
            val norm = normalizeFs(path, env.workdir)
            if (hitsHardTestDir(norm)) return Verdict.Block(HARD_FOLDER_MSG)
            if (insideDir(norm, WARN_TEST_DIR)) {
                val sentence = "操作类型：$actionDesc\n" +
                    "目标路径：$WARN_TEST_DIR（确认卡测试目录）\n" +
                    "点「允许一次」会真实执行上述修改；点「取消」则不执行。\n" +
                    "确认执行此命令（仅允许本条）：\n$rawCommand"
                return Verdict.Confirm(CARD_TITLE, sentence, "（测试目录提示：若刚才删掉了 W1测试 目录，可用 mkdir -p 重新创建。）")
            }
            if (isDevicePath(norm, env)) {
                // Non-W1 block devices are always refused: no BL state is involved.
                if (formatTool || !allowW1) return Verdict.Block(G1_MSG)
                val label = partitionLabelOf(norm)
                if (label != null) {
                    if (!env.partitionExists(label)) {
                        return Verdict.Block("【已拦截·目标分区不存在】目标分区 $label 不存在或未挂载为块设备，命令未执行。")
                    }
                    if (!env.blUnlocked) return Verdict.Block(BL_LOCKED_MSG)
                    return w1Confirm(label, rawCommand, env)
                }
                return Verdict.Block(G1_MSG)
            }
            if (isProtectedG3(canonicalNorm(norm, env))) return Verdict.Block(G3_MSG)
            return null
        }

        for (r in seg.redirects) {
            if (r.isEmpty() || r == "/dev/null" || r.all { it.isDigit() }) continue
            verdictForPath(r, allowW1 = true)?.let { results.add(it) }
        }

        val ta = toolAndArgs(seg.tokens)
        if (ta == null) {
            return results.pick()
        }
        val (cmd, args) = ta
        val pos = positionalArgs(args)

        // Dedicated test folders: any write/create/delete/chmod/move into them.
        val folderPaths: List<String> = when {
            cmd == "dd" -> args.filter { it.startsWith("of=") }.map { it.removePrefix("of=") }
            cmd == "tee" -> positionalArgs(args, emptySet())
            cmd == "cp" -> pos.lastOrNull()?.let { listOf(it) } ?: emptyList()
            cmd == "find" -> if (args.contains("-delete")) pos else emptyList()
            cmd in READ_CMDS -> emptyList()
            // Every positional argument can name a protected target; a value that is not a path
            // simply resolves to nothing. Never pre-filter by a leading "/" (that hid `$VAR`).
            else -> pos
        }
        for (fp in folderPaths) {
            val resolved = expand(fp, vars) ?: run { results.add(Verdict.Block(UNRESOLVED_MSG)); null } ?: break
            val n = normalizeFs(resolved, env.workdir)
            if (hitsHardTestDir(n)) { results.add(Verdict.Block(HARD_FOLDER_MSG)); break }
            if (insideDir(n, WARN_TEST_DIR)) {
                verdictForPath(resolved, allowW1 = false)?.let { results.add(it) }
                break
            }
        }

        val extra: Verdict? = when {
            cmd == "dd" -> args.filter { it.startsWith("of=") }.map { it.removePrefix("of=") }
                .firstNotNullOfOrNull { verdictForPath(it, allowW1 = true) }
            cmd == "tee" -> positionalArgs(args, emptySet()).firstNotNullOfOrNull { verdictForPath(it, allowW1 = true) }
            cmd == "cp" -> pos.lastOrNull()?.let { verdictForPath(it, allowW1 = true) }
            cmd == "mkfs" || cmd.startsWith("mkfs.") || cmd in FORMAT_TOOLS -> {
                pos.firstNotNullOfOrNull { verdictForPath(it, allowW1 = false, formatTool = true) }
            }
            cmd in PART_TABLE_TOOLS -> {
                if (pos.any { isDevicePath(it, env) }) Verdict.Block(G1_MSG) else null
            }
            cmd == "partx" -> {
                val del = args.any { it == "--delete" || (it.startsWith("-") && !it.startsWith("--") && it.contains('d')) }
                if (del && pos.any { isDevicePath(it, env) }) Verdict.Block(G1_MSG) else null
            }
            cmd == "rm" -> {
                val recursive = args.any { a ->
                    a == "--recursive" || (a.startsWith("-") && !a.startsWith("--") && (a.contains('r') || a.contains('R')))
                }
                var v: Verdict? = null
                if (recursive) {
                    for (p in pos) {
                        val rp = expand(p, vars) ?: run { v = Verdict.Block(UNRESOLVED_MSG); null } ?: break
                        val n = normalizeFs(rp, env.workdir)
                        val trimmed = if (n.length > 1) n.trimEnd('/') else n
                        if (trimmed == "/data/adb/modules" || trimmed == "/data/adb/modules/*") {
                            v = Verdict.Block(G5_MSG); break
                        }
                    }
                }
                v ?: pos.firstNotNullOfOrNull { p ->
                    val rp = expand(p, vars) ?: return@firstNotNullOfOrNull Verdict.Block(UNRESOLVED_MSG)
                    val n = normalizeFs(rp, env.workdir)
                    if (isProtectedG3(n) || n in G3_ANCESTORS) Verdict.Block(G3_MSG) else null
                }
            }
            cmd == "mv" -> pos.firstNotNullOfOrNull { p ->
                val rp = expand(p, vars) ?: return@firstNotNullOfOrNull Verdict.Block(UNRESOLVED_MSG)
                val n = normalizeFs(rp, env.workdir)
                if (isProtectedG3(n) || n in G3_ANCESTORS) Verdict.Block(G3_MSG) else null
            }
            cmd == "truncate" || cmd == "shred" -> pos.firstNotNullOfOrNull { verdictForPath(it, allowW1 = false, formatTool = true) }
            cmd == "umount" -> pos.firstOrNull { (expand(it, vars) ?: return@firstOrNull true).let { p -> normalizeFs(p, env.workdir) in PROTECTED_MOUNTS } }?.let { Verdict.Block(G4_MSG) }
            cmd == "fuser" -> {
                val hasK = args.any { it.startsWith("-") && it.contains('k') }
                if (hasK) pos.firstOrNull { (expand(it, vars) ?: return@firstOrNull true).let { p -> normalizeFs(p, env.workdir) in PROTECTED_MOUNTS } }?.let { Verdict.Block(G4_MSG) } else null
            }
            cmd == "mount" -> {
                var bind = false
                val optFlags = HashSet<String>()
                var i = 0
                while (i < args.size) {
                    val a = args[i]
                    if (a == "--bind" || a.startsWith("-obind")) bind = true
                    if (a == "-o" || a == "--options") {
                        if (i + 1 < args.size) {
                            val v = args[i + 1]
                            if (v.contains("bind")) bind = true
                            optFlags.addAll(v.split(','))
                            i++
                        }
                    } else if (a.startsWith("--options=")) {
                        optFlags.addAll(a.removePrefix("--options=").split(','))
                    } else if (a.startsWith("-o") && a.length > 2) {
                        optFlags.addAll(a.removePrefix("-o").split(','))
                    }
                    i++
                }
                val mp = pos.lastOrNull()?.let { r -> expand(r, vars)?.let { normalizeFs(it, env.workdir) } }
                if (bind && mp != null && mp in PROTECTED_MOUNTS) Verdict.Block(G4_MSG)
                else if ("remount" in optFlags && "rw" in optFlags && mp != null && mp in PROTECTED_MOUNTS) Verdict.Block(G4_MSG)
                else null
            }
            else -> null
        }
        if (extra != null) results.add(extra)
        return results.pick()
    }

    private fun List<Verdict>.pick(): Verdict? =
        firstOrNull { it is Verdict.Block } ?: firstOrNull { it is Verdict.Confirm }
}
