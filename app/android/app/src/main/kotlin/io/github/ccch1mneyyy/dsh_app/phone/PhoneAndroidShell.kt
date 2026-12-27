package io.github.ccch1mneyyy.dsh_app.phone

import android.content.Context

/** The native backend is selected only by App settings, never by model arguments. */
fun interface PhoneShellExecutor {
    fun execute(ownerId: Long, command: String, timeoutMs: Long, stillWanted: () -> Boolean,
                confirm: (String, Int) -> Decision): Map<String, Any?>
}

/** Separate from UI grants: per-turn shell approval, unless 始终免确认 explicitly covers Shell too. */
object PhoneAndroidShell {
    const val MAX_COMMAND_BYTES = 8 * 1024
    const val DEFAULT_TIMEOUT_MS = 30_000L
    const val MAX_TIMEOUT_MS = 120_000L

    /** 本轮允许 key for shell commands (they have no target app). */
    const val GRANT = "android-shell"
    data class Request(val command: String, val timeoutMs: Long)

    fun parse(args: Args): Request? {
        if (!args.onlyKeys("command", "timeout_ms")) return null
        val command = args.strictText("command") ?: return null
        if (!validCommand(command)) return null
        val timeout = if (args.provided("timeout_ms")) args.strictInt("timeout_ms")?.toLong() ?: return null
            else DEFAULT_TIMEOUT_MS
        if (timeout !in 100L..MAX_TIMEOUT_MS) return null
        return Request(command, timeout)
    }

    fun validCommand(command: String): Boolean = command.isNotBlank() &&
        command.toByteArray(Charsets.UTF_8).size <= MAX_COMMAND_BYTES && command.none {
            (it.code < 32 && it !in "\n\r\t") || it.code in 0x7f..0x9f ||
                it.code == 0x061c || it.code in 0x200e..0x200f || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069
        }

    fun failure(code: String): Map<String, Any?> = linkedMapOf(
        "started" to false, "backend" to null, "uid" to null, "exitCode" to null,
        "stdout" to "", "stderr" to "", "timedOut" to false, "cancelled" to (code == "cancelled"),
        "truncated" to false, "errorCode" to code,
    )

    /** Shell grants are per command; unavailable or unanswered UI is not a user denial. */
    fun confirmationError(decision: Decision): String? = when (decision) {
        Decision.ALLOW_ONCE, Decision.ALLOW_APP_FOR_TASK -> null
        Decision.UNAVAILABLE -> "confirmationUnavailable"
        Decision.TIMEOUT -> "confirmationTimeout"
        Decision.STOP -> "cancelled"
        else -> "confirmationDenied"
    }

    fun run(request: Request, owner: PhoneTasks.Owner, tasks: PhoneTasks, scope: SerialWorker.Scope,
            executor: PhoneShellExecutor?, enabled: () -> Boolean, locked: () -> Boolean,
            gate: () -> UserGate?, ui: PhoneUiText, alwaysAllow: () -> Boolean = { false },
            guardContext: Context? = null, promptAvailable: () -> Boolean = { true }): Map<String, Any?> {
        fun live() = tasks.isCurrent(owner) && !tasks.isPaused && enabled() && !locked() &&
            !Thread.currentThread().isInterrupted
        // 通道未开启 / 锁屏 / 本轮已结束 refuse this one command; they never end the turn.
        if (!enabled()) return failure("disabled")
        if (locked()) return failure("locked")
        if (!tasks.isCurrent(owner) || tasks.isPaused || Thread.currentThread().isInterrupted) return failure("stopped")
        if (executor == null) return failure("unsupported")
        var preApproved = false
        var guardPostNote: String? = null
        // AI 防变砖护栏：硬拒不弹卡直接拦；W1 在「始终免确认 / 本轮允许」豁免之前独立弹风险确认卡。
        if (guardContext != null) {
            val needBl = BrickGuard.needsBlState(request.command)
            when (val verdict = BrickGuard.decide(request.command, BrickGuardService.env(guardContext, null, needBl))) {
                is BrickGuard.Verdict.Block -> return failure("brickGuardBlocked") + ("message" to verdict.message)
                is BrickGuard.Verdict.Confirm -> {
                    if (!live()) return failure("cancelled")
                    if (!promptAvailable()) {
                        return failure("brickGuardNoPrompt") + ("message" to
                            "无法弹出「风险修改确认」卡：本应用当前没有可用的确认界面，命令未执行。" +
                            "请在系统设置里为本应用开启无障碍服务（或把 App 切到前台）后重试；不要绕过。")
                    }
                    val prompt = ConfirmRequest(
                        sentence = verdict.sentence, appLabel = null, packageName = null,
                        firstInApp = false, timeoutMs = 60_000L, allowRound = false, owner = owner, title = verdict.title,
                    )
                    val decision = scope.userWait {
                        if (live()) gate()?.confirm(prompt) ?: Decision.UNAVAILABLE else Decision.STOP
                    }
                    val guardErr = confirmationError(decision)
                    if (guardErr != null) {
                        return failure(guardErr) + ("message" to "风险修改确认卡未放行（未点允许、超时或弹卡不可用），命令未执行。")
                    }
                    preApproved = true
                    guardPostNote = verdict.postNote
                }
                BrickGuard.Verdict.Allow -> Unit
            }
        }
        val result = executor.execute(owner.taskId, request.command, request.timeoutMs, ::live) { backend, uid ->
            if (preApproved) return@execute Decision.ALLOW_ONCE
            val grantName = "$GRANT:$backend:$uid"
            if (!live()) Decision.STOP
            else if (!io.github.ccch1mneyyy.dsh_app.phone.shell.ShellProtocol.validUid(backend, uid)) Decision.DENY
            else if (alwaysAllow()) Decision.ALLOW_ONCE
            else if (tasks.hasGrant(null, grantName)) Decision.ALLOW_ONCE
            else {
                val prompt = ConfirmRequest(
                    ui.get("phone_shell_confirm",
                        "执行 Android 系统命令（%1\$s，UID %2\$s）。这可能修改系统或应用数据；屏幕操作的免确认不适用：\n\n%3\$s",
                        backend, uid.toString(), request.command), // l10n:keep test default
                    appLabel = null, packageName = null, firstInApp = false, owner = owner,
                )
                val decision = scope.userWait { if (live()) gate()?.confirm(prompt) ?: Decision.UNAVAILABLE else Decision.STOP }
                if (decision == Decision.ALLOW_APP_FOR_TASK) tasks.confirmIfCurrent(owner, grant = PhoneTasks.grantKey(null, grantName))
                if (live()) decision else Decision.STOP
            }
        }
        val base = if (result["errorCode"] == "confirmationTimeout")
            result + ("message" to "用户未回应确认卡；命令没有执行。") else result // l10n:keep agent tool result
        return guardPostNote?.let { base + ("message" to it) } ?: base
    }
}
