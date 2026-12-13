package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * 主进程侧的副屏会话管理：起 app_process 子进程、拿 displayId、维护帧、负责回收。
 *
 * 关键点：主进程自己没有权限创建可承载 task 的虚拟屏（DisplayManagerService 会按
 * ADD_TRUSTED_DISPLAY / CAPTURE_VIDEO_OUTPUT 校验调用 uid），所以必须把创建动作
 * 甩给一个 root 起的 app_process 子进程，由它 setuid(1000) 之后用系统 Context 建屏。
 * 主进程只负责把 ImageReader 的 Surface 交过去，并接回 displayId。
 */
object VirtualDisplayHost {

    private val lock = Any()
    private var current: Session? = null

    /** 可选的帧回调：需要实时预览时挂上；截图默认走内部的 FrameStore。 */
    @Volatile
    var onFrame: ((Image) -> Unit)? = null

    class Session internal constructor(
        val displayId: Int,
        val width: Int,
        val height: Int,
        val reader: ImageReader,
        private val process: java.lang.Process,
        private val frameThread: HandlerThread,
        private val frameStore: FrameStore,
        val selfCheck: VdContract.VdSelfCheck?
    ) {
        val isAlive: Boolean get() = process.isAlive

        /** 优先取 ImageReader 的最新一帧；没有帧时返回 null，由调用方决定是否走无障碍截图。 */
        fun captureLatestFrame(timeoutMs: Long = 800L): Bitmap? {
            frameStore.request()
            return frameStore.await(timeoutMs)
        }

        fun close() {
            runCatching {
                process.outputStream.write("release\n".toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                process.outputStream.close()
            }
            runCatching { if (process.isAlive) process.destroy() }
            runCatching { reader.setOnImageAvailableListener(null, null) }
            runCatching { reader.close() }
            runCatching { frameStore.close() }
            runCatching { frameThread.quitSafely() }
        }
    }

    data class Failure(
        val code: String,
        val detail: String,
        val stage: String,
        val className: String? = null,
        val methodName: String? = null,
        val parameterCount: Int? = null,
        val flagsHex: String? = null,
        val missing: String? = null,
        val actualPolicy: Int? = null
    )

    data class EnsureResult(
        val session: Session?,
        val failure: Failure?,
        val selfCheck: VdContract.VdSelfCheck?
    ) {
        val ok: Boolean get() = session != null
    }

    fun currentDisplayId(): Int = synchronized(lock) { current?.displayId } ?: Display.DEFAULT_DISPLAY

    /** 截图优先取当前副屏的 ImageReader 最新帧；没有帧返回 null。 */
    fun captureLatestFrame(displayId: Int, timeoutMs: Long = 800L): Bitmap? {
        val session = synchronized(lock) {
            current?.takeIf { it.displayId == displayId }
        } ?: return null
        return session.captureLatestFrame(timeoutMs)
    }

    /** 返回可用的副屏；已有有效会话就复用，失效则重建一次。 */
    fun ensureDisplay(context: Context): EnsureResult = synchronized(lock) {
        current?.let { session ->
            val display = runCatching {
                context.getSystemService(DisplayManager::class.java)?.getDisplay(session.displayId)
            }.getOrNull()
            if (session.isAlive && display != null && display.isValid &&
                VdContract.hasRequiredDisplayFlags(display.flags)
            ) {
                return EnsureResult(session, null, session.selfCheck)
            }
            session.close()
            current = null
        }
        create(context).also { result ->
            if (result.ok) current = result.session
        }
    }

    fun release() = synchronized(lock) {
        current?.close()
        current = null
    }

    private fun create(context: Context): EnsureResult {
        val metrics = physicalMetrics(context)
            ?: return EnsureResult(null, Failure("PHYSICAL_METRICS_UNAVAILABLE", "physical display metrics unavailable", "physical-metrics"), null)
        val width = metrics[0]
        val height = metrics[1]
        val densityDpi = metrics[2]

        val appContext = context.applicationContext
        val frames = try {
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        } catch (error: Throwable) {
            return EnsureResult(null, Failure("IMAGE_READER_FAILED", error.javaClass.simpleName, "image-reader"), null)
        }
        val frameThread = HandlerThread("vd-frames").apply { start() }
        val frameStore = FrameStore()
        frames.setOnImageAvailableListener({ reader ->
            val image = runCatching { reader.acquireLatestImage() }.getOrNull()
                ?: return@setOnImageAvailableListener
            try {
                onFrame?.invoke(image)
                frameStore.onImage(image)
            } finally {
                runCatching { image.close() }
            }
        }, Handler(frameThread.looper))

        val token = VdSurfaceRegistry.register(frames.surface)
        var process: java.lang.Process? = null
        var accepted = false
        try {
            val apkPath = appContext.applicationInfo.sourceDir
            val command = "CLASSPATH=${shellQuote(apkPath)} " +
                "app_process /system/bin ${VdContract.BRIDGE_CLASS}"
            val child = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            process = child

            val readyLatch = CountDownLatch(1)
            val selfCheckLatch = CountDownLatch(1)
            val disconnected = AtomicBoolean(false)
            val resolvedDisplayId = AtomicInteger(0)
            val failure = AtomicReference<Failure?>(null)
            val selfCheck = AtomicReference<VdContract.VdSelfCheck?>(null)

            thread(name = "vd-bridge-stdout", isDaemon = true) {
                try {
                    BufferedReader(InputStreamReader(child.inputStream, Charsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith(VdContract.SELF_CHECK_PREFIX)) {
                                val parsed = parseSelfCheck(line.removePrefix(VdContract.SELF_CHECK_PREFIX))
                                if (parsed != null) {
                                    selfCheck.set(parsed)
                                    selfCheckLatch.countDown()
                                }
                            } else if (line.startsWith(VdContract.READY_PREFIX)) {
                                resolvedDisplayId.set(
                                    line.removePrefix(VdContract.READY_PREFIX).trim().toIntOrNull() ?: 0
                                )
                                readyLatch.countDown()
                            } else if (line.startsWith(VdContract.RESULT_PREFIX)) {
                                failure.set(parseFailure(line.removePrefix(VdContract.RESULT_PREFIX)))
                                readyLatch.countDown()
                            }
                        }
                    }
                } catch (_: java.io.IOException) {
                    // 管道关闭与子进程退出走同一条失效路径。
                } finally {
                    disconnected.set(true)
                    readyLatch.countDown()
                    selfCheckLatch.countDown()
                }
            }

            val payload = JSONObject()
                .put("action", "hold")
                .put("user_id", Process.myUid() / 100000)
                .put("authority", VdContract.surfaceAuthority(appContext.packageName))
                .put("surface_token", token)
                .put("width", width)
                .put("height", height)
                .put("density_dpi", densityDpi)
                .toString() + "\n"
            child.outputStream.write(payload.toByteArray(Charsets.UTF_8))
            child.outputStream.flush()

            val awaited = runCatching { readyLatch.await(5, TimeUnit.SECONDS) }.getOrDefault(false)
            val displayId = resolvedDisplayId.get()
            val knownFailure = failure.get()
            if (!awaited || disconnected.get() || !child.isAlive) {
                return EnsureResult(
                    null,
                    knownFailure ?: Failure(
                        "BRIDGE_EXIT_WITHOUT_RESULT",
                        if (disconnected.get()) "bridge disconnected before ready" else "bridge did not report ready",
                        "wait-ready"
                    ),
                    selfCheck.get()
                )
            }
            if (knownFailure != null || displayId <= 0) {
                return EnsureResult(null, knownFailure ?: Failure("INVALID_DISPLAY_ID", "displayId=$displayId", "ready"), selfCheck.get())
            }

            // 自检必须紧跟 READY 到达；缺少就意味着子进程协议不完整，不能静默当作成功。
            if (!runCatching { selfCheckLatch.await(2, TimeUnit.SECONDS) }.getOrDefault(false) || selfCheck.get() == null) {
                return EnsureResult(
                    null,
                    Failure("SELF_CHECK_UNAVAILABLE", "bridge did not emit VD_SELFCHECK", "self-check"),
                    null
                )
            }
            val check = selfCheck.get()!!
            if (!check.ok) {
                return EnsureResult(null, Failure(check.code, "self-check failed", "self-check", flagsHex = check.displayFlagsHex, missing = check.missingFlags, actualPolicy = check.imePolicyActual), check)
            }

            accepted = true
            return EnsureResult(Session(displayId, width, height, frames, child, frameThread, frameStore, check), null, check)
        } catch (error: Throwable) {
            val detail = error.javaClass.simpleName + ": " + (error.message ?: "")
            val rootDenied = detail.contains("Cannot run program \"su\"") ||
                detail.contains("Permission denied") ||
                detail.contains("error=13")
            return EnsureResult(
                null,
                Failure(
                    if (rootDenied) "ROOT_UNAVAILABLE" else "BRIDGE_START_FAILED",
                    if (rootDenied) {
                        "$detail · 请确认 KernelSU/FinaSU 已给 io.github.ccch1mneyyy.dsh_app.test 授权 root"
                    } else {
                        detail
                    },
                    "start"
                ),
                null
            )
        } finally {
            VdSurfaceRegistry.unregister(token)
            if (!accepted) {
                runCatching { process?.let { if (it.isAlive) it.destroy() } }
                runCatching { frames.setOnImageAvailableListener(null, null) }
                runCatching { frames.close() }
                runCatching { frameStore.close() }
                runCatching { frameThread.quitSafely() }
            }
        }
    }

    private fun parseFailure(raw: String): Failure {
        return runCatching {
            val obj = JSONObject(raw.trim())
            Failure(
                code = obj.optString("code", "BRIDGE_ERROR"),
                detail = obj.optString("reason", obj.optString("detail", "")),
                stage = obj.optString("stage", "bridge"),
                className = obj.optString("class").ifEmpty { null },
                methodName = obj.optString("method").ifEmpty { null },
                parameterCount = if (obj.has("params")) obj.optInt("params") else null,
                flagsHex = obj.optString("flags").ifEmpty { null },
                missing = obj.optString("missing").ifEmpty { null },
                actualPolicy = if (obj.has("actual_policy")) obj.optInt("actual_policy") else null
            )
        }.getOrElse {
            Failure("BRIDGE_ERROR", "invalid VD_RESULT: $raw", "parse-result")
        }
    }

    private fun parseSelfCheck(raw: String): VdContract.VdSelfCheck? = runCatching {
        val obj = JSONObject(raw.trim())
        VdContract.VdSelfCheck(
            ok = obj.optBoolean("ok", false),
            code = obj.optString("code", "SELF_CHECK_ERROR"),
            displayId = obj.optInt("display_id", 0),
            uid = obj.optInt("uid", -1),
            displayFlags = obj.optInt("display_flags", 0),
            displayFlagsHex = obj.optString("display_flags_hex", "0x0"),
            trusted = obj.optBoolean("trusted", false),
            ownFocus = obj.optBoolean("own_focus", false),
            stealTopFocusDisabled = obj.optBoolean("steal_top_focus_disabled", false),
            missingFlags = obj.optString("missing", "none"),
            imePolicyExpected = obj.optInt("ime_policy_expected", VdContract.IME_POLICY_HIDE),
            imePolicyActual = if (obj.has("ime_policy_actual")) obj.optInt("ime_policy_actual") else null,
            imePolicyOk = obj.optBoolean("ime_policy_ok", false)
        )
    }.getOrNull()

    /** 与物理主屏一致的画幅；副屏不跟随旋转，避免跨应用跳转时重建 Surface。 */
    private fun physicalMetrics(context: Context): IntArray? = runCatching {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return@runCatching null
        val display = manager.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching null
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return@runCatching null
        // getRealMetrics 在横屏时会返回旋转后的 2608x1200；副屏固定为物理面板的自然
        // 方向，不能跟随当前 Activity/系统旋转，因此统一取短边为宽、长边为高。
        val width = minOf(metrics.widthPixels, metrics.heightPixels)
        val height = maxOf(metrics.widthPixels, metrics.heightPixels)
        intArrayOf(width, height, metrics.densityDpi)
    }.getOrNull()

    fun shellQuote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"

    internal class FrameStore {
        private val lock = Object()
        @Volatile private var latest: Bitmap? = null
        @Volatile private var requestedUntilMs: Long = 0L

        fun request() {
            requestedUntilMs = SystemClock.elapsedRealtime() + 1500L
            synchronized(lock) { lock.notifyAll() }
        }

        fun onImage(image: Image) {
            if (SystemClock.elapsedRealtime() > requestedUntilMs) return
            val decoded = imageToBitmap(image) ?: return
            synchronized(lock) {
                latest?.recycle()
                latest = decoded
                lock.notifyAll()
            }
        }

        fun await(timeoutMs: Long): Bitmap? {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            synchronized(lock) {
                while (true) {
                    latest?.let { return it.copy(Bitmap.Config.ARGB_8888, false) ?: it }
                    val left = deadline - SystemClock.elapsedRealtime()
                    if (left <= 0L) return null
                    try {
                        lock.wait(left)
                    } catch (_: InterruptedException) {
                        return null
                    }
                }
            }
        }

        fun close() {
            synchronized(lock) {
                latest?.recycle()
                latest = null
                lock.notifyAll()
            }
        }

        private fun imageToBitmap(image: Image): Bitmap? {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            if (pixelStride <= 0 || rowStride <= 0 || width <= 0 || height <= 0) return null
            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + if (rowPadding > 0) rowPadding / pixelStride else 0
            val padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(buffer)
            if (paddedWidth == width) return padded
            val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
            if (cropped !== padded) padded.recycle()
            return cropped
        }
    }
}
