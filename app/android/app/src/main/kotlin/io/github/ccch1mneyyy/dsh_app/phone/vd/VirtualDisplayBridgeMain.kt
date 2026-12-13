package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.Display
import android.view.Surface
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess
import org.json.JSONObject

/**
 * app_process 子进程入口。由主进程这样拉起：
 *
 *   CLASSPATH=<apk> app_process /system/bin io.github.ccch1mneyyy.dsh_app.phone.vd.VirtualDisplayBridgeMain
 *
 * 这个进程以 uid 0 起步，先切到 uid 1000（system），再用系统 Context 建屏，
 * 于是 DisplayManagerService 看到的调用者就是 android 而不是你的 App，
 * DisplayInfo 的 owner 也会是 android —— 这一点直接决定应用能否被放上副屏。
 *
 * 协议（stdin / stdout，逐行）：
 *   入：{"action":"hold","authority":"...","surface_token":"...","width":..,"height":..,"density_dpi":..}
 *   出：VD_SELFCHECK:{...}              建屏后的结构化自检
 *       VD_READY:<displayId>           建屏成功，随后保持存活
 *       VD_RESULT:{...}                失败原因（code / stage / class / method / params / flags / missing / actual_policy）
 *   入：release                        收到即释放并退出；stdin 断开同样退出
 *
 * 另有一个一次性动作：
 *   入：{"action":"move_to_main","display_id":7,"package_name":"..."}  把副屏里的 RootTask 搬回主屏
 *   出：VD_RESULT:{"ok":true,"task_id":..}
 */
internal object VirtualDisplayBridgeMain {

    private const val READY_PREFIX = VdContract.READY_PREFIX
    private const val RESULT_PREFIX = VdContract.RESULT_PREFIX
    private const val SELF_CHECK_PREFIX = VdContract.SELF_CHECK_PREFIX

    // 静态强引用：防止 ART 在 Looper 等待期间回收局部引用、触发 VirtualDisplay 的 finalize 把屏释放掉。
    @Volatile
    private var retainedDisplay: android.hardware.display.VirtualDisplay? = null

    @Volatile
    private var retainedSurface: Surface? = null

    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        try {
            val uid = Process.myUid()
            if (uid != VdContract.UID_ROOT && uid != VdContract.UID_SYSTEM) {
                emitFailure(
                    code = "ROOT_REQUIRED",
                    stage = "uid-check",
                    reason = "bridge must start as uid 0 or 1000, actual=$uid"
                )
                exitProcess(1)
            }
            exemptHiddenApis()
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()

            val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
            val first = reader.readLine()?.trim().orEmpty()
            if (first.isEmpty()) {
                emitFailure("EMPTY_REQUEST", "read-request", "stdin closed before first request")
                exitProcess(1)
            }
            val request = JSONObject(first)
            when (request.optString("action")) {
                "hold" -> hold(request, reader)
                "move_to_main" -> {
                    emit(RESULT_PREFIX, moveTaskToMain(request))
                    exitProcess(0)
                }
                "move_task_to_display" -> {
                    emit(RESULT_PREFIX, moveTaskToDisplay(request))
                    exitProcess(0)
                }
                else -> {
                    emitFailure("UNKNOWN_ACTION", "dispatch", "action=${request.optString("action")}")
                    exitProcess(1)
                }
            }
        } catch (throwable: Throwable) {
            emitFailure(
                code = "BRIDGE_ERROR",
                stage = "main",
                reason = throwable.javaClass.simpleName + ": " + (throwable.message ?: "")
            )
            exitProcess(1)
        }
    }

    private fun hold(request: JSONObject, reader: BufferedReader) {
        val width = request.optInt("width", 1080).coerceIn(320, 4096)
        val height = request.optInt("height", 2400).coerceIn(320, 4096)
        val densityDpi = request.optInt("density_dpi", 420).coerceIn(120, 960)
        val authority = request.optString("authority").trim()
        val userId = request.optInt("user_id", 0)

        val surfaceResult = acquireSurfaceFromApp(authority, userId, request.optString("surface_token"))
        val surface = surfaceResult.surface
        if (surface == null || !surface.isValid) {
            emitFailure(
                code = "SURFACE_UNAVAILABLE",
                stage = surfaceResult.failure?.stage ?: "surface",
                reason = surfaceResult.failure?.reason ?: "provider returned no valid Surface",
                className = surfaceResult.failure?.className,
                methodName = surfaceResult.failure?.methodName,
                parameterCount = surfaceResult.failure?.parameterCount
            )
            exitProcess(1)
        }

        val uidFailure = switchToSystemUidIfPossible()
        if (uidFailure != null) {
            runCatching { surface.release() }
            emitFailure("SETUID_FAILED", "setuid", uidFailure)
            exitProcess(1)
        }

        val created = createTrustedVirtualDisplay(surface, width, height, densityDpi)
        val display = created.display
        if (display == null) {
            runCatching { surface.release() }
            val failure = created.failure
            emitFailure(
                code = failure?.code ?: "CREATE_DISPLAY_FAILED",
                stage = failure?.stage ?: "create-display",
                reason = failure?.reason ?: "DisplayManagerGlobal returned null",
                className = failure?.className,
                methodName = failure?.methodName,
                parameterCount = failure?.parameterCount
            )
            exitProcess(1)
        }

        val displayId = display.display?.displayId ?: Display.INVALID_DISPLAY
        if (displayId <= 0) {
            runCatching { display.release() }
            runCatching { surface.release() }
            emitFailure("INVALID_DISPLAY_ID", "display-id", "displayId=$displayId")
            exitProcess(1)
        }

        retainedDisplay = display
        retainedSurface = surface

        val flags = display.display.flags
        val ime = hideImeOnDisplay(displayId)
        val selfCheck = buildSelfCheck(displayId, flags, ime)
        emitSelfCheck(selfCheck)

        if (!VdContract.hasRequiredDisplayFlags(flags)) {
            releaseRetained()
            emitFailure(
                code = "MISSING_DISPLAY_FLAGS",
                stage = "display-flags",
                reason = "required TRUSTED/OWN_FOCUS/STEAL_TOP_FOCUS_DISABLED not all present",
                flagsHex = "0x" + Integer.toHexString(flags),
                missing = VdContract.describeMissingDisplayFlags(flags)
            )
            exitProcess(1)
        }

        if (!ime.ok) {
            releaseRetained()
            emitFailure(
                code = "DISPLAY_IME_ISOLATION_UNAVAILABLE",
                stage = "ime-policy",
                reason = ime.reason,
                actualPolicy = ime.actualPolicy
            )
            exitProcess(1)
        }

        println("${VdContract.READY_PREFIX}$displayId")
        System.out.flush()

        val mainHandler = Handler(Looper.getMainLooper())
        Thread({
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.trim() == "release") break
                }
            } catch (_: Throwable) {
                // 宿主进程已死，走释放路径。
            } finally {
                mainHandler.post {
                    releaseRetained()
                    exitProcess(0)
                }
            }
        }, "vd-stdin-watcher").apply {
            isDaemon = true
            start()
        }

        try {
            Looper.loop()
        } finally {
            releaseRetained()
        }
        exitProcess(0)
    }

    private fun releaseRetained() {
        val display = retainedDisplay
        val surface = retainedSurface
        retainedDisplay = null
        retainedSurface = null
        runCatching { display?.release() }
        runCatching { surface?.release() }
    }

    private fun emit(prefix: String, json: JSONObject) {
        println(prefix + json.toString())
        System.out.flush()
    }

    private fun emitFailure(
        code: String,
        stage: String,
        reason: String,
        className: String? = null,
        methodName: String? = null,
        parameterCount: Int? = null,
        flagsHex: String? = null,
        missing: String? = null,
        actualPolicy: Int? = null
    ) {
        val json = JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("stage", stage)
            .put("reason", reason)
            .put("uid", Process.myUid())
        if (className != null) json.put("class", className)
        if (methodName != null) json.put("method", methodName)
        if (parameterCount != null) json.put("params", parameterCount)
        if (flagsHex != null) json.put("flags", flagsHex)
        if (missing != null) json.put("missing", missing)
        if (actualPolicy != null) json.put("actual_policy", actualPolicy)
        emit(RESULT_PREFIX, json)
    }

    private fun emitSelfCheck(check: VdContract.VdSelfCheck) {
        val json = JSONObject()
            .put("ok", check.ok)
            .put("code", check.code)
            .put("display_id", check.displayId)
            .put("uid", check.uid)
            .put("display_flags", check.displayFlags)
            .put("display_flags_hex", check.displayFlagsHex)
            .put("trusted", check.trusted)
            .put("own_focus", check.ownFocus)
            .put("steal_top_focus_disabled", check.stealTopFocusDisabled)
            .put("missing", check.missingFlags)
            .put("ime_policy_expected", check.imePolicyExpected)
            .put("ime_policy_ok", check.imePolicyOk)
        if (check.imePolicyActual != null) json.put("ime_policy_actual", check.imePolicyActual)
        emit(SELF_CHECK_PREFIX, json)
    }

    private fun buildSelfCheck(displayId: Int, flags: Int, ime: ImeResult): VdContract.VdSelfCheck {
        val flagsOk = VdContract.hasRequiredDisplayFlags(flags)
        val ok = flagsOk && ime.ok && ime.actualPolicy == VdContract.IME_POLICY_HIDE
        val code = when {
            !flagsOk -> "MISSING_DISPLAY_FLAGS"
            !ime.ok -> "DISPLAY_IME_ISOLATION_UNAVAILABLE"
            else -> "OK"
        }
        return VdContract.VdSelfCheck(
            ok = ok,
            code = code,
            displayId = displayId,
            uid = Process.myUid(),
            displayFlags = flags,
            displayFlagsHex = "0x" + Integer.toHexString(flags),
            trusted = flags and VdContract.DISPLAY_FLAG_TRUSTED != 0,
            ownFocus = flags and VdContract.DISPLAY_FLAG_OWN_FOCUS != 0,
            stealTopFocusDisabled = flags and VdContract.DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED != 0,
            missingFlags = VdContract.describeMissingDisplayFlags(flags),
            imePolicyExpected = VdContract.IME_POLICY_HIDE,
            imePolicyActual = ime.actualPolicy,
            imePolicyOk = ime.ok && ime.actualPolicy == VdContract.IME_POLICY_HIDE
        )
    }

    private fun switchToSystemUidIfPossible(): String? {
        if (Process.myUid() != VdContract.UID_ROOT) return null
        return runCatching {
            Class.forName("android.system.Os")
                .getMethod("setuid", Int::class.javaPrimitiveType)
                .invoke(null, VdContract.UID_SYSTEM)
            if (Process.myUid() != VdContract.UID_SYSTEM) {
                "Os.setuid(${VdContract.UID_SYSTEM}) returned but uid=${Process.myUid()}"
            } else {
                null
            }
        }.getOrElse { throwable ->
            "reflection android.system.Os.setuid(int) failed: " +
                throwable.javaClass.simpleName + ": " + (throwable.message ?: "")
        }
    }

    /**
     * hidden API 豁免。
     * uid < 10000 的进程本来就在 ART 的受信任调用者范围里，这一步只是兜底。
     */
    private fun exemptHiddenApis() {
        runCatching {
            val vmRuntime = Class.forName("dalvik.system.VMRuntime")
            val runtime = vmRuntime.getMethod("getRuntime").invoke(null)
            vmRuntime.getMethod("setHiddenApiExemptions", Array<String>::class.java)
                .invoke(runtime, *arrayOf<Any?>(arrayOf("Landroid/", "Lcom/android/")))
        }
    }

    // ---------------------------------------------------------------- Surface

    private class SurfaceFailure(
        val stage: String,
        val reason: String,
        val className: String? = null,
        val methodName: String? = null,
        val parameterCount: Int? = null
    )

    private class SurfaceResult(val surface: Surface?, val failure: SurfaceFailure?)

    /**
     * 通过 ContentProvider.call 从宿主 App 取 Surface。
     * 取完立刻 removeContentProviderExternal，避免一直占着对方进程。
     */
    @Suppress("DEPRECATION")
    private fun acquireSurfaceFromApp(authority: String, userId: Int, surfaceToken: String?): SurfaceResult {
        if (authority.isBlank() || surfaceToken.isNullOrBlank()) {
            return SurfaceResult(null, SurfaceFailure("surface", "authority or surface_token is empty"))
        }
        val activityManager = try {
            Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
                ?: return SurfaceResult(null, SurfaceFailure("activity-manager", "ActivityManager.getService() returned null"))
        } catch (error: Throwable) {
            return SurfaceResult(
                null,
                SurfaceFailure(
                    "activity-manager",
                    "reflection android.app.ActivityManager.getService() failed: " + error.javaClass.simpleName,
                    className = "android.app.ActivityManager",
                    methodName = "getService",
                    parameterCount = 0
                )
            )
        }
        val iActivityManager = try {
            Class.forName("android.app.IActivityManager")
        } catch (error: Throwable) {
            return SurfaceResult(
                null,
                SurfaceFailure(
                    "activity-manager-class",
                    "Class.forName(android.app.IActivityManager) failed",
                    className = "android.app.IActivityManager"
                )
            )
        }
        val iContentProvider = try {
            Class.forName("android.content.IContentProvider")
        } catch (error: Throwable) {
            return SurfaceResult(
                null,
                SurfaceFailure(
                    "content-provider-class",
                    "Class.forName(android.content.IContentProvider) failed",
                    className = "android.content.IContentProvider"
                )
            )
        }
        val binderToken = Binder()

        val holder = runCatching {
            val method = iActivityManager.methods.firstOrNull {
                it.name == "getContentProviderExternal" && it.parameterTypes.getOrNull(0) == String::class.java
            } ?: return SurfaceResult(
                null,
                SurfaceFailure(
                    "get-provider-method",
                    "IActivityManager.getContentProviderExternal(String,int,IBinder[,String]) not found",
                    className = "android.app.IActivityManager",
                    methodName = "getContentProviderExternal",
                    parameterCount = 3
                )
            )
            if (method.parameterCount !in 3..4) {
                return SurfaceResult(
                    null,
                    SurfaceFailure(
                        "get-provider-params",
                        "unexpected getContentProviderExternal parameterCount=${method.parameterCount}",
                        className = "android.app.IActivityManager",
                        methodName = "getContentProviderExternal",
                        parameterCount = method.parameterCount
                    )
                )
            }
            val args = arrayOfNulls<Any?>(method.parameterCount)
            args[0] = authority
            args[1] = userId
            args[2] = binderToken
            if (method.parameterCount == 4) args[3] = "root"
            method.invoke(activityManager, *args)
        }.getOrElse { error ->
            return SurfaceResult(
                null,
                SurfaceFailure(
                    "get-provider-call",
                    "getContentProviderExternal failed: " + error.javaClass.simpleName + ": " + (error.message ?: ""),
                    className = "android.app.IActivityManager",
                    methodName = "getContentProviderExternal",
                    parameterCount = 3
                )
            )
        } ?: return SurfaceResult(null, SurfaceFailure("get-provider-null", "getContentProviderExternal returned null"))

        return try {
            val provider = holder.javaClass.getField("provider").get(holder)
                ?: return SurfaceResult(null, SurfaceFailure("provider-field", "ContentProviderHolder.provider is null"))
            val callMethod = iContentProvider.methods.firstOrNull {
                it.name == "call" && it.parameterCount == 5 &&
                    it.parameterTypes[2] == String::class.java &&
                    it.parameterTypes[4] == Bundle::class.java
            } ?: return SurfaceResult(
                null,
                SurfaceFailure(
                    "call-method",
                    "IContentProvider.call(AttributionSource|String,String,String,String,Bundle) not found",
                    className = "android.content.IContentProvider",
                    methodName = "call",
                    parameterCount = 5
                )
            )
            val extras = Bundle().apply {
                putInt(VdContract.EXTRA_PROTOCOL_VERSION, VdContract.PROTOCOL_VERSION)
                putString(VdContract.EXTRA_TOKEN, surfaceToken)
            }
            val firstArg = buildCallingAttribution(callMethod.parameterTypes[0])
            val reply = callMethod.invoke(
                provider,
                firstArg,
                authority,
                VdContract.SURFACE_METHOD,
                null,
                extras
            ) as? Bundle ?: return SurfaceResult(null, SurfaceFailure("call-reply", "provider returned non-Bundle"))
            @Suppress("DEPRECATION")
            val surface = reply.getParcelable(VdContract.EXTRA_SURFACE) as? Surface
            if (surface == null) {
                SurfaceResult(null, SurfaceFailure("surface-extra", "provider Bundle has no Surface"))
            } else {
                SurfaceResult(surface, null)
            }
        } catch (error: Throwable) {
            SurfaceResult(
                null,
                SurfaceFailure(
                    "provider-call",
                    "IContentProvider.call failed: " + error.javaClass.simpleName + ": " + (error.message ?: ""),
                    className = "android.content.IContentProvider",
                    methodName = "call",
                    parameterCount = 5
                )
            )
        } finally {
            runCatching {
                val remove = iActivityManager.methods.firstOrNull {
                    it.name == "removeContentProviderExternalAsUser" && it.parameterCount == 3
                }
                if (remove != null) {
                    remove.invoke(activityManager, authority, binderToken, userId)
                } else {
                    iActivityManager.methods.firstOrNull {
                        it.name == "removeContentProviderExternal" && it.parameterCount == 2
                    }?.invoke(activityManager, authority, binderToken)
                }
            }
        }
    }

    /** Android 12+ 的 call 首参是 AttributionSource，更早是 callingPackage 字符串。 */
    private fun buildCallingAttribution(expectedType: Class<*>): Any {
        if (expectedType == String::class.java) return "root"
        return runCatching {
            val builderClass = expectedType.declaredClasses.firstOrNull { it.simpleName == "Builder" }
                ?: return "root"
            val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
            builderClass.getMethod("setPackageName", String::class.java).invoke(builder, "root")
            builderClass.getMethod("build").invoke(builder) as Any
        }.getOrDefault("root")
    }

    // ---------------------------------------------------------- 建屏（全反射）

    private class ReflectedFailure(
        val code: String,
        val stage: String,
        val reason: String,
        val className: String? = null,
        val methodName: String? = null,
        val parameterCount: Int? = null
    ) : Exception(reason)

    private class CreateResult(
        val display: android.hardware.display.VirtualDisplay?,
        val failure: ReflectedFailure?
    )

    /**
     * 必须全反射：VirtualDisplayConfig / DisplayManager.createVirtualDisplay(VirtualDisplayConfig)
     * 都是 @SystemApi，公开 SDK 里没有这些符号，普通工程直接 import 会编译不过。
     */
    private fun createTrustedVirtualDisplay(
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int
    ): CreateResult {
        return try {
            val activityThreadClass = try {
                Class.forName("android.app.ActivityThread")
            } catch (error: Throwable) {
                return CreateResult(
                    null,
                    ReflectedFailure(
                        "REFLECT_CLASS_NOT_FOUND",
                        "activity-thread",
                        "Class.forName(android.app.ActivityThread) failed",
                        "android.app.ActivityThread"
                    )
                )
            }
            val thread = try {
                activityThreadClass.getMethod("systemMain").invoke(null)
            } catch (error: Throwable) {
                return CreateResult(
                    null,
                    ReflectedFailure(
                        "REFLECT_METHOD_NOT_FOUND",
                        "activity-thread",
                        "ActivityThread.systemMain() failed: " + error.javaClass.simpleName,
                        "android.app.ActivityThread",
                        "systemMain",
                        0
                    )
                )
            }
            val systemContext = try {
                activityThreadClass.getMethod("getSystemContext").invoke(thread) as? android.content.Context
                    ?: return CreateResult(
                        null,
                        ReflectedFailure(
                            "REFLECT_METHOD_NOT_FOUND",
                            "activity-thread",
                            "ActivityThread.getSystemContext() returned null",
                            "android.app.ActivityThread",
                            "getSystemContext",
                            0
                        )
                    )
            } catch (error: Throwable) {
                return CreateResult(
                    null,
                    ReflectedFailure(
                        "REFLECT_METHOD_NOT_FOUND",
                        "activity-thread",
                        "ActivityThread.getSystemContext() failed: " + error.javaClass.simpleName,
                        "android.app.ActivityThread",
                        "getSystemContext",
                        0
                    )
                )
            }

            val config = try {
                buildVirtualDisplayConfig(VdContract.DISPLAY_NAME, width, height, densityDpi, surface)
            } catch (failure: ReflectedFailure) {
                return CreateResult(null, failure)
            }

            val globalClass = try {
                Class.forName("android.hardware.display.DisplayManagerGlobal")
            } catch (error: Throwable) {
                return CreateResult(
                    null,
                    ReflectedFailure(
                        "REFLECT_CLASS_NOT_FOUND",
                        "display-manager-global",
                        "Class.forName(android.hardware.display.DisplayManagerGlobal) failed",
                        "android.hardware.display.DisplayManagerGlobal"
                    )
                )
            }
            val global = try {
                globalClass.getMethod("getInstance").invoke(null)
                    ?: return CreateResult(
                        null,
                        ReflectedFailure(
                            "REFLECT_METHOD_NOT_FOUND",
                            "display-manager-global",
                            "DisplayManagerGlobal.getInstance() returned null",
                            "android.hardware.display.DisplayManagerGlobal",
                            "getInstance",
                            0
                        )
                    )
            } catch (error: Throwable) {
                return CreateResult(
                    null,
                    ReflectedFailure(
                        "REFLECT_METHOD_NOT_FOUND",
                        "display-manager-global",
                        "DisplayManagerGlobal.getInstance() failed: " + error.javaClass.simpleName,
                        "android.hardware.display.DisplayManagerGlobal",
                        "getInstance",
                        0
                    )
                )
            }
            val create = globalClass.methods.firstOrNull {
                it.name == "createVirtualDisplay" && it.parameterCount >= 3 &&
                    it.parameterTypes[0] == android.content.Context::class.java &&
                    it.parameterTypes[2].name == "android.hardware.display.VirtualDisplayConfig"
            } ?: return CreateResult(
                null,
                ReflectedFailure(
                    "REFLECT_METHOD_NOT_FOUND",
                    "create-display",
                    "DisplayManagerGlobal.createVirtualDisplay(Context,MediaProjection,VirtualDisplayConfig[,..]) not found",
                    "android.hardware.display.DisplayManagerGlobal",
                    "createVirtualDisplay",
                    3
                )
            )
            val args = arrayOfNulls<Any?>(create.parameterCount)
            args[0] = systemContext
            args[1] = null // MediaProjection：不需要录屏授权，我们直接持有 Surface
            args[2] = config
            for (index in 3 until args.size) args[index] = null
            val display = create.invoke(global, *args) as? android.hardware.display.VirtualDisplay
                ?: return CreateResult(
                    null,
                    ReflectedFailure(
                        "CREATE_DISPLAY_FAILED",
                        "create-display",
                        "DisplayManagerGlobal.createVirtualDisplay returned null",
                        "android.hardware.display.DisplayManagerGlobal",
                        "createVirtualDisplay",
                        create.parameterCount
                    )
                )
            CreateResult(display, null)
        } catch (failure: ReflectedFailure) {
            CreateResult(null, failure)
        } catch (error: Throwable) {
            CreateResult(
                null,
                ReflectedFailure(
                    "CREATE_DISPLAY_FAILED",
                    "create-display",
                    "createTrustedVirtualDisplay failed: " + error.javaClass.simpleName + ": " + (error.message ?: "")
                )
            )
        }
    }

    private fun buildVirtualDisplayConfig(
        name: String,
        width: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface
    ): Any {
        val configClass = try {
            Class.forName("android.hardware.display.VirtualDisplayConfig")
        } catch (error: Throwable) {
            throw ReflectedFailure(
                "REFLECT_CLASS_NOT_FOUND",
                "virtual-display-config",
                "Class.forName(android.hardware.display.VirtualDisplayConfig) failed",
                "android.hardware.display.VirtualDisplayConfig"
            )
        }
        val builderClass = configClass.declaredClasses.firstOrNull { it.simpleName == "Builder" }
            ?: throw ReflectedFailure(
                "REFLECT_CLASS_NOT_FOUND",
                "virtual-display-config",
                "VirtualDisplayConfig.Builder not found",
                "android.hardware.display.VirtualDisplayConfig",
                "Builder",
                0
            )
        val builder = try {
            builderClass
                .getConstructor(
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                .newInstance(name, width, height, densityDpi)
        } catch (error: Throwable) {
            throw ReflectedFailure(
                "REFLECT_METHOD_NOT_FOUND",
                "virtual-display-config",
                "VirtualDisplayConfig.Builder(String,int,int,int) failed: " + error.javaClass.simpleName,
                "android.hardware.display.VirtualDisplayConfig\$Builder",
                "<init>",
                4
            )
        }
        try {
            builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
        } catch (error: Throwable) {
            throw ReflectedFailure(
                "REFLECT_METHOD_NOT_FOUND",
                "virtual-display-config",
                "VirtualDisplayConfig.Builder.setSurface(Surface) failed: " + error.javaClass.simpleName,
                "android.hardware.display.VirtualDisplayConfig\$Builder",
                "setSurface",
                1
            )
        }
        if (!VdContract.isAllowedVirtualDisplayFlags(VdContract.TRUSTED_INTERACTIVE_FLAGS)) {
            throw ReflectedFailure(
                "INVALID_DISPLAY_FLAGS",
                "virtual-display-config",
                "VirtualDisplayConfig flags contain an unsupported bit: 0x" +
                    Integer.toHexString(VdContract.TRUSTED_INTERACTIVE_FLAGS),
                "android.hardware.display.VirtualDisplayConfig\$Builder",
                "setFlags",
                1
            )
        }
        try {
            builderClass.getMethod("setFlags", Int::class.javaPrimitiveType)
                .invoke(builder, VdContract.TRUSTED_INTERACTIVE_FLAGS)
        } catch (error: Throwable) {
            throw ReflectedFailure(
                "REFLECT_METHOD_NOT_FOUND",
                "virtual-display-config",
                "VirtualDisplayConfig.Builder.setFlags(int) failed: " + error.javaClass.simpleName,
                "android.hardware.display.VirtualDisplayConfig\$Builder",
                "setFlags",
                1
            )
        }
        return try {
            builderClass.getMethod("build").invoke(builder)
                ?: throw ReflectedFailure(
                    "CREATE_DISPLAY_FAILED",
                    "virtual-display-config",
                    "VirtualDisplayConfig.Builder.build() returned null",
                    "android.hardware.display.VirtualDisplayConfig\$Builder",
                    "build",
                    0
                )
        } catch (failure: ReflectedFailure) {
            throw failure
        } catch (error: Throwable) {
            throw ReflectedFailure(
                "REFLECT_METHOD_NOT_FOUND",
                "virtual-display-config",
                "VirtualDisplayConfig.Builder.build() failed: " + error.javaClass.simpleName,
                "android.hardware.display.VirtualDisplayConfig\$Builder",
                "build",
                0
            )
        }
    }

    // ------------------------------------------------------------ IME 策略

    private class ImeResult(val ok: Boolean, val reason: String, val actualPolicy: Int? = null)

    /**
     * 副屏必须设 DISPLAY_IME_POLICY_HIDE。
     * 默认策略是 FALLBACK_DISPLAY：副屏里的输入框一聚焦，软键盘会弹到主屏上，
     * 用户正在主屏打字就会被打断。设成 HIDE 后副屏内自己处理输入、不外溢。
     */
    private fun hideImeOnDisplay(displayId: Int): ImeResult {
        if (!VdContract.isVirtual(displayId)) return ImeResult(false, "INVALID_DISPLAY_ID")
        val wms = try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "window") as? IBinder
                ?: return ImeResult(false, "WMS_BINDER_NULL")
            Class.forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        } catch (error: Throwable) {
            return ImeResult(false, "WMS_UNAVAILABLE: " + error.javaClass.simpleName)
        }

        val setPolicy = wms.javaClass.methods.firstOrNull {
            it.name == "setDisplayImePolicy" && it.parameterCount == 2
        } ?: return ImeResult(false, "SET_POLICY_METHOD_MISSING")
        val getPolicy = wms.javaClass.methods.firstOrNull {
            it.name == "getDisplayImePolicy" && it.parameterCount == 1
        } ?: return ImeResult(false, "GET_POLICY_METHOD_MISSING")

        // 刚建好的 DisplayContent 里策略缓存可能还没同步，短重试之后再决定是否放弃。
        val delays = longArrayOf(0L, 15L, 30L, 50L)
        var lastActual: Int? = null
        for (delay in delays) {
            if (delay > 0L) runCatching { Thread.sleep(delay) }
            runCatching { setPolicy.invoke(wms, displayId, VdContract.IME_POLICY_HIDE) }
            lastActual = runCatching { getPolicy.invoke(wms, displayId) as? Int }.getOrNull()
            if (lastActual == VdContract.IME_POLICY_HIDE) {
                return ImeResult(true, "OK", lastActual)
            }
        }
        return ImeResult(false, "IME_POLICY_MISMATCH", lastActual)
    }

    // -------------------------------------------------------- 副屏搬回主屏

    /**
     * 把副屏里的 RootTask 原位移到物理主屏（DEFAULT_DISPLAY），用于收银台、验证码、
     * 安全窗口这类必须让用户亲自看的场合。必须由 uid 0 进程调用。
     */
    private fun moveTaskToMain(request: JSONObject): JSONObject =
        moveTaskToDisplayInternal(request, Display.DEFAULT_DISPLAY)

    /**
     * Android 16 的 SafeActivityOptions 会以 ADD_TRUSTED_DISPLAY 权限拒绝 am start --display。
     * 这里保留给 DisplayOps 的最后兜底：先在主屏启动，再把 RootTask 搬到目标副屏。
     */
    private fun moveTaskToDisplay(request: JSONObject): JSONObject =
        moveTaskToDisplayInternal(
            request,
            request.optInt("target_display_id", Display.DEFAULT_DISPLAY)
        )

    private fun moveTaskToDisplayInternal(request: JSONObject, targetDisplayId: Int): JSONObject {
        val displayId = request.optInt("display_id", Display.INVALID_DISPLAY)
        val targetPackage = request.optString("package_name").trim()
        val atmClass = try {
            Class.forName("android.app.ActivityTaskManager")
        } catch (error: Throwable) {
            return JSONObject().put("ok", false).put("code", "ATM_UNAVAILABLE")
                .put("reason", "Class.forName(android.app.ActivityTaskManager) failed")
        }
        val service = try {
            atmClass.getMethod("getService").invoke(null)
                ?: return JSONObject().put("ok", false).put("code", "ATM_UNAVAILABLE")
                    .put("reason", "ActivityTaskManager.getService() returned null")
        } catch (error: Throwable) {
            return JSONObject().put("ok", false).put("code", "ATM_UNAVAILABLE")
                .put("reason", "ActivityTaskManager.getService() failed: " + error.javaClass.simpleName)
        }
        val serviceClass = service.javaClass

        val rawTasks: List<*> = runCatching {
            var result: List<*>? = null
            for (method in serviceClass.methods.filter { it.name == "getTasks" }) {
                result = runCatching {
                    when (method.parameterCount) {
                        1 -> method.invoke(service, 50) as? List<*>
                        3 -> method.invoke(service, 50, false, false) as? List<*>
                        4 -> method.invoke(service, 50, false, false, Display.INVALID_DISPLAY) as? List<*>
                        else -> null
                    }
                }.getOrNull()
                if (result != null) break
            }
            result
        }.getOrNull().orEmpty()

        var matchedTaskId = -1
        for (item in rawTasks) {
            val taskInfo = item ?: continue
            val taskDisplayId = readIntField(taskInfo, "displayId", Display.INVALID_DISPLAY)
            val topPackage = readTopPackage(taskInfo)
            val displayMatches = displayId > 0 && taskDisplayId == displayId
            val packageMatches = targetPackage.isNotEmpty() && topPackage == targetPackage
            if (displayMatches || packageMatches) {
                matchedTaskId = readIntField(taskInfo, "taskId", -1)
                if (displayMatches && packageMatches) break
            }
        }

        if (matchedTaskId <= 0) {
            return JSONObject().put("ok", false).put("code", "TASK_NOT_FOUND")
                .put("display_id", displayId).put("package_name", targetPackage)
        }

        val moveMethod = serviceClass.methods.firstOrNull {
            it.name == "moveRootTaskToDisplay" && it.parameterCount == 2
        } ?: return JSONObject().put("ok", false).put("code", "MOVE_METHOD_NOT_FOUND")
            .put("class", "android.app.IActivityTaskManager")
            .put("method", "moveRootTaskToDisplay")
            .put("params", 2)
            .put("task_id", matchedTaskId)

        val move = runCatching {
            val returned = moveMethod.invoke(service, matchedTaskId, targetDisplayId)
            // Android 16 的 IActivityTaskManager.moveRootTaskToDisplay 是 void 方法，
            // Method.invoke() 正常返回 null；只有 Boolean false 才是明确的拒绝。
            if (returned is Boolean && !returned) {
                error("moveRootTaskToDisplay returned false")
            }
        }
        val moveError = move.exceptionOrNull()
        if (moveError != null) {
            return JSONObject()
                .put("ok", false)
                .put("code", "MOVE_FAILED")
                .put("reason", moveError.javaClass.name + ": " + (moveError.message ?: "unknown"))
                .put("class", "android.app.IActivityTaskManager")
                .put("method", "moveRootTaskToDisplay")
                .put("params", 2)
                .put("task_id", matchedTaskId)
                .put("target_display_id", targetDisplayId)
        }
        val focusMethod = serviceClass.methods.firstOrNull {
            it.name == "setFocusedRootTask" && it.parameterCount == 1
        }
        runCatching { focusMethod?.invoke(service, matchedTaskId) }
        return JSONObject()
            .put("ok", true)
            .put("code", "OK")
            .put("task_id", matchedTaskId)
            .put("target_display_id", targetDisplayId)
    }

    private fun readIntField(target: Any, name: String, fallback: Int): Int {
        return runCatching {
            var field = runCatching { target.javaClass.getField(name) }.getOrNull()
            if (field == null) field = runCatching { target.javaClass.getDeclaredField(name) }.getOrNull()
            val found = field ?: return fallback
            found.isAccessible = true
            found.getInt(target)
        }.getOrDefault(fallback)
    }

    private fun readTopPackage(taskInfo: Any): String? {
        val names = arrayOf("topActivity", "baseActivity")
        for (name in names) {
            val value = runCatching {
                var field = runCatching { taskInfo.javaClass.getField(name) }.getOrNull()
                if (field == null) field = runCatching { taskInfo.javaClass.getDeclaredField(name) }.getOrNull()
                val found = field ?: return@runCatching null
                found.isAccessible = true
                found.get(taskInfo)
            }.getOrNull()
            val packageName = value?.let {
                runCatching { it.javaClass.getMethod("getPackageName").invoke(it) as? String }.getOrNull()
            }
            if (!packageName.isNullOrBlank()) return packageName
        }
        val baseIntent = runCatching {
            var field = runCatching { taskInfo.javaClass.getField("baseIntent") }.getOrNull()
            if (field == null) field = runCatching { taskInfo.javaClass.getDeclaredField("baseIntent") }.getOrNull()
            val found = field ?: return@runCatching null
            found.isAccessible = true
            found.get(taskInfo)
        }.getOrNull()
        return runCatching {
            baseIntent?.javaClass?.getMethod("getComponent")?.invoke(baseIntent)?.let {
                it.javaClass.getMethod("getPackageName").invoke(it) as? String
            }
        }.getOrNull()
    }
}
