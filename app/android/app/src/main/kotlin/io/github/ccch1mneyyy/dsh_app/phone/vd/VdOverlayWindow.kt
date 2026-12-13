package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.text.InputType
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import io.github.ccch1mneyyy.dsh_app.phone.a11y.PhoneA11yService
import java.io.File
import java.io.FileOutputStream

/**
 * 主进程里的副屏悬浮层。
 *
 * 它只负责两件事：
 * 1. 在主屏显示 56dp 的可拖动悬浮标；
 * 2. 点开悬浮面板，把 VirtualDisplayHost 的 ImageReader 帧显示在 VdPreviewView 上，
 *    并把面板触摸换算成 DisplayOps 的 input -d 注入。
 *
 * VirtualDisplay 的创建、Surface 交接、app_process 子进程和 setuid(1000) 全部不在这里发生。
 */
class VdOverlayWindow(
    private val appContext: Context,
    private val onError: (String) -> Unit,
    private val onStopRequested: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val alive = java.util.concurrent.atomic.AtomicBoolean(false)
    private var started = false
    private var windowContext: Context? = null
    private var windowManager: WindowManager? = null
    private var windowType: Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private var bubble: VdBubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panel: VdPanelView? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var session: VirtualDisplayHost.Session? = null
    private var displayId: Int = 0
    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    private var panelVisible = false
    private var panelFullScreen = false
    private var creating = false
    private var launchedForSession = false
    private var idleRelease: Runnable? = null
    private var touchSession: DisplayOps.TouchSession? = null

    private var bubbleDownRawX = 0f
    private var bubbleDownRawY = 0f
    private var bubbleStartX = 0
    private var bubbleStartY = 0
    private var bubbleDragging = false
    private var bubbleDownAt = 0L
    private var longPress: Runnable? = null

    @Volatile
    var lastError: String? = null
        private set

    /** 返回 false 表示悬浮窗没有成功挂到 WindowManager。 */
    fun start(): Boolean {
        if (started) return true
        alive.set(true)
        val host = chooseHost()
        windowContext = host.first
        windowType = host.second
        val manager = host.first.getSystemService(WindowManager::class.java)
        if (manager == null) {
            fail("WINDOW_MANAGER_UNAVAILABLE")
            return false
        }
        windowManager = manager

        val metrics = displayMetrics()
        val size = host.first.vdDp(56)
        val params = WindowManager.LayoutParams(
            size,
            size,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "VdOverlayBubble"
            x = (metrics.widthPixels - size - host.first.vdDp(12)).coerceAtLeast(0)
            y = (metrics.heightPixels / 3).coerceAtLeast(0)
        }
        val view = VdBubbleView(host.first, host.first.vdDp(56)).apply {
            setOnClickListener { togglePanel() }
            setOnTouchListener { _, event -> onBubbleTouch(event) }
        }
        if (!addView(view, params)) {
            fail("BUBBLE_ADD_FAILED")
            return false
        }
        bubble = view
        bubbleParams = params
        started = true
        return true
    }

    fun stop() {
        if (!alive.get() && !started) return
        alive.set(false)
        started = false
        closeTouchSession()
        idleRelease?.let { main.removeCallbacks(it) }
        idleRelease = null
        stopFramePump()
        runCatching { VirtualDisplayHost.release() }
        session = null
        displayId = 0
        panel?.let { removeView(it) }
        panel = null
        panelParams = null
        panelVisible = false
        bubble?.let { removeView(it) }
        bubble = null
        bubbleParams = null
        windowManager = null
        windowContext = null
    }

    private fun chooseHost(): Pair<Context, Int> {
        val a11y = PhoneA11yService.instance
        if (a11y != null) {
            runCatching {
                return a11y.overlayWindowContext() to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            }.onFailure { Log.w(TAG, "accessibility overlay context unavailable", it) }
        }
        val context = createAppOverlayContext()
        return context to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    }

    /**
     * API 30+ 的 createWindowContext 在旧 android.jar 里没有符号；用反射调用，
     * 失败时退回 application context。窗口类型仍然是 TYPE_APPLICATION_OVERLAY。
     */
    private fun createAppOverlayContext(): Context {
        if (Build.VERSION.SDK_INT < 30) return appContext
        return try {
            val display = appContext.getSystemService(DisplayManager::class.java)
                ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
                ?: return appContext
            val displayContext = appContext.createDisplayContext(display)
            val method = Context::class.java.getMethod(
                "createWindowContext",
                Int::class.javaPrimitiveType,
                android.os.Bundle::class.java
            )
            method.invoke(
                displayContext,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                null
            ) as? Context ?: appContext
        } catch (error: Exception) {
            Log.w(TAG, "createWindowContext unavailable, using application context", error)
            appContext
        }
    }

    private fun displayMetrics(): DisplayMetrics {
        val metrics = DisplayMetrics()
        val display = windowManager?.defaultDisplay
            ?: appContext.getSystemService(DisplayManager::class.java)
                ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) {
            val fallback = appContext.resources.displayMetrics
            metrics.setTo(fallback)
        }
        return metrics
    }

    private fun onBubbleTouch(event: MotionEvent): Boolean {
        val params = bubbleParams ?: return false
        val manager = windowManager ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                bubbleDownRawX = event.rawX
                bubbleDownRawY = event.rawY
                bubbleStartX = params.x
                bubbleStartY = params.y
                bubbleDownAt = event.eventTime
                bubbleDragging = false
                longPress?.let { main.removeCallbacks(it) }
                longPress = Runnable {
                    if (!bubbleDragging) {
                        main.post { panel?.setStatus("拖动悬浮标可移动；点按打开副屏") }
                    }
                }.also { main.postDelayed(it, 700L) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - bubbleDownRawX
                val dy = event.rawY - bubbleDownRawY
                val slop = ViewConfiguration.get(appContext).scaledTouchSlop
                if (!bubbleDragging && (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop)) {
                    bubbleDragging = true
                    longPress?.let { main.removeCallbacks(it) }
                    longPress = null
                }
                if (bubbleDragging) {
                    val metrics = displayMetrics()
                    params.x = (bubbleStartX + dx.toInt())
                        .coerceIn(0, (metrics.widthPixels - params.width).coerceAtLeast(0))
                    params.y = (bubbleStartY + dy.toInt())
                        .coerceIn(0, (metrics.heightPixels - params.height).coerceAtLeast(0))
                    runCatching { manager.updateViewLayout(bubble, params) }
                        .onFailure { Log.w(TAG, "bubble move failed", it) }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                longPress?.let { main.removeCallbacks(it) }
                longPress = null
                val wasClick = !bubbleDragging &&
                    event.eventTime - bubbleDownAt <= 700L
                if (wasClick) bubble?.performClick()
                bubbleDragging = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                longPress?.let { main.removeCallbacks(it) }
                longPress = null
                bubbleDragging = false
                return true
            }
        }
        return false
    }

    private fun togglePanel() {
        if (panelVisible) closePanel() else openPanel()
    }

    private fun openPanel() {
        if (!alive.get()) return
        val context = windowContext ?: return
        if (panel == null) {
            panel = VdPanelView(
                context = context,
                onMinimize = { closePanel() },
                onRetry = { ensureSession() },
                onOpenUrl = { launchConfiguredUrl(force = true) },
                onScreenshot = { captureScreenshot() },
                onWindows = { probeWindows() },
                onFullScreen = { togglePanelFullScreen() },
                onSendText = { sendTextToDisplay(it) },
                onPaste = { pasteClipboardToDisplay() },
                onStop = {
                    stop()
                    onStopRequested()
                }
            ).apply {
                preview.listener = object : VdPreviewView.Listener {
                    override fun onTap(x: Int, y: Int) {
                        resetIdleRelease()
                        Thread({
                            DisplayOps.tapOnDisplay(displayId, x, y)
                        }, "vd-overlay-tap").start()
                    }

                    override fun onTouchDown(x: Int, y: Int) {
                        resetIdleRelease()
                        closeTouchSession()
                        touchSession = DisplayOps.startTouchSession(displayId)?.also { it.down(x, y) }
                    }

                    override fun onTouchMove(x: Int, y: Int) {
                        resetIdleRelease()
                        touchSession?.move(x, y)
                    }

                    override fun onTouchUp(x: Int, y: Int) {
                        resetIdleRelease()
                        touchSession?.up(x, y)
                        touchSession?.close()
                        touchSession = null
                    }

                    override fun onTouchCancel() {
                        touchSession?.cancel()
                        touchSession?.close()
                        touchSession = null
                    }

                    override fun onInteraction() {
                        resetIdleRelease()
                    }
                }
            }
        }
        val current = panel ?: return
        val params = panelParams ?: panelLayoutParams(context)
        if (current.parent == null) {
            if (!addView(current, params)) {
                fail("PANEL_ADD_FAILED")
                return
            }
            panelParams = params
        }
        current.visibility = View.VISIBLE
        panelVisible = true
        resetIdleRelease()
        if (session == null) {
            ensureSession()
        } else {
            current.setDisplaySize(session!!.width, session!!.height)
            current.setStatus(sessionStatus(session!!))
            startFramePump()
        }
    }

    private fun sessionStatus(value: VirtualDisplayHost.Session): String {
        val check = value.selfCheck
        val flags = check?.displayFlagsHex ?: "?"
        val ime = check?.imePolicyActual?.toString() ?: "?"
        return "副屏 ${value.displayId} 已连接 · flags=$flags · IME=$ime"
    }

    /** 面板“截图”：优先 ImageReader 最新帧，无帧才走 AccessibilityService.takeScreenshot(displayId)。 */
    private fun captureScreenshot() {
        val current = session ?: return
        val id = current.displayId
        panel?.setStatus("正在截图 $id…")
        Thread({
            val bitmap = runCatching {
                val service = PhoneA11yService.instance
                if (service != null) {
                    DisplayOps.screenshotOnDisplay(service, id)
                } else {
                    current.captureLatestFrame(800L)
                }
            }.getOrNull()
            val path = bitmap?.let { saveScreenshot(it) }
            main.post {
                if (alive.get()) {
                    panel?.setStatus(
                        if (path != null) "截图已保存：$path"
                        else "截图失败：ImageReader 无帧且无障碍不可用"
                    )
                }
            }
        }, "vd-overlay-screenshot").start()
    }

    private fun saveScreenshot(bitmap: Bitmap): String? = runCatching {
        val dir = appContext.getExternalFilesDir("vd-screenshots") ?: appContext.filesDir
        dir.mkdirs()
        val file = File(dir, "vd-${System.currentTimeMillis()}.png")
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        file.absolutePath
    }.onFailure { Log.w(TAG, "screenshot save failed", it) }
        .getOrNull()
        .also { bitmap.recycle() }

    /** 面板“窗口”：走 AccessibilityService.getWindowsOnAllDisplays(displayId)，显示窗口数与顶层包名。 */
    private fun probeWindows() {
        val current = session ?: return
        val service = PhoneA11yService.instance
        if (service == null) {
            panel?.setStatus("窗口读取失败：无障碍服务未连接")
            return
        }
        panel?.setStatus("正在读取窗口…")
        Thread({
            val result = runCatching {
                DisplayOps.observeOnDisplay(service, current.displayId)
            }.getOrNull()
            val packageName = runCatching {
                result?.active?.root?.packageName?.toString()
            }.getOrNull()
            main.post {
                if (alive.get()) {
                    panel?.setStatus(
                        if (result == null) "窗口读取失败"
                        else "窗口 ${result.windows.size} 个 · 顶层 ${packageName ?: "未知"}"
                    )
                }
            }
        }, "vd-overlay-windows").start()
    }

    private fun closeTouchSession() {
        touchSession?.cancel()
        touchSession?.close()
        touchSession = null
    }

    private fun sendTextToDisplay(text: String) {
        if (text.isEmpty()) {
            panel?.setStatus("先输入要发送的文字")
            return
        }
        val id = displayId
        if (id == 0) {
            panel?.setStatus("副屏还没准备好")
            return
        }
        panel?.setStatus("正在发送文字…")
        Thread({
            val ok = DisplayOps.textOrPasteOnDisplay(appContext, id, text)
            main.post {
                if (alive.get()) {
                    panel?.setStatus(
                        if (ok) "已发送文字（${text.length} 字）"
                        else "发送失败：请先在副屏里点中输入框"
                    )
                }
            }
        }, "vd-overlay-text").start()
    }

    private fun pasteClipboardToDisplay() {
        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
        if (text.isEmpty()) {
            panel?.setStatus("剪贴板为空")
            return
        }
        sendTextToDisplay(text)
    }

    private fun togglePanelFullScreen() {
        val current = panel ?: return
        val params = panelParams ?: return
        panelFullScreen = !panelFullScreen
        updatePanelSize(session)
        runCatching { windowManager?.updateViewLayout(current, params) }
            .onFailure { Log.w(TAG, "panel fullscreen failed", it) }
        current.setStatus(if (panelFullScreen) "全屏预览：可直接拖动验证码" else "已退出全屏")
    }

    private fun closePanel() {
        // “收起”只隐藏预览面板，副屏和其中的任务继续运行；释放只能走“停止”或服务销毁。
        closeTouchSession()
        if (panelFullScreen) {
            panelFullScreen = false
            updatePanelSize(session)
        }
        panelVisible = false
        panel?.visibility = View.GONE
        stopFramePump()
        resetIdleRelease()
    }

    private fun ensureSession() {
        if (creating || !alive.get()) return
        creating = true
        panel?.setStatus("正在创建副屏…")
        Thread({
            val result = VirtualDisplayHost.ensureDisplay(appContext)
            main.post {
                creating = false
                if (!alive.get()) {
                    result.session?.close()
                    return@post
                }
                val newSession = result.session
                if (newSession == null) {
                    val failure = result.failure
                    val message = "建屏失败: " + (failure?.code ?: "UNKNOWN") +
                        (failure?.detail?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                    panel?.setStatus(message)
                    fail(message)
                    return@post
                }
                session = newSession
                displayId = newSession.displayId
                launchedForSession = false
                panel?.setDisplaySize(newSession.width, newSession.height)
                updatePanelSize(newSession)
                panel?.setStatus(sessionStatus(newSession))
                startFramePump()
                resetIdleRelease()
                launchConfiguredUrl(force = false)
            }
        }, "vd-overlay-create").start()
    }

    private fun launchConfiguredUrl(force: Boolean) {
        if (!alive.get() || session == null) return
        if (!force && launchedForSession) return
        val url = VdOverlayService.configuredUrl(appContext)
        if (url.isBlank()) return
        launchedForSession = true
        val id = displayId
        Thread({
            val opened = DisplayOps.launchUrlOnVirtualDisplay(appContext, id, url)
            main.post {
                if (alive.get()) {
                    val base = session?.let { sessionStatus(it) } ?: "副屏 $id 已连接"
                    panel?.setStatus(
                        if (opened) "$base · 已打开网页"
                        else "$base · 网页启动失败，可点「网页」重试"
                    )
                }
            }
        }, "vd-overlay-url").start()
    }

    private fun startFramePump() {
        if (!panelVisible || frameThread != null) return
        val currentSession = session ?: return
        val thread = HandlerThread("vd-overlay-frames").apply { start() }
        frameThread = thread
        val handler = Handler(thread.looper)
        frameHandler = handler
        val pump = object : Runnable {
            override fun run() {
                if (!alive.get() || !panelVisible) return
                val bitmap = runCatching { currentSession.captureLatestFrame(120L) }.getOrNull()
                if (bitmap != null) {
                    main.post {
                        if (alive.get() && panelVisible) panel?.setFrame(bitmap) else bitmap.recycle()
                    }
                }
                handler.postDelayed(this, 100L)
            }
        }
        handler.post(pump)
    }

    private fun stopFramePump() {
        frameHandler?.removeCallbacksAndMessages(null)
        frameHandler = null
        frameThread?.quitSafely()
        frameThread = null
    }

    private fun resetIdleRelease() {
        // 悬浮标/面板收起后不自动释放副屏；任务可能正在副屏后台运行。显式“停止”才 release。
        idleRelease?.let { main.removeCallbacks(it) }
        idleRelease = null
    }

    private fun panelLayoutParams(context: Context): WindowManager.LayoutParams {
        val metrics = displayMetrics()
        val width = minOf(metrics.widthPixels - context.vdDp(24), context.vdDp(360))
            .coerceAtLeast(context.vdDp(240))
        val height = minOf(
            (width * 2608f / 1200f).toInt(),
            metrics.heightPixels - context.vdDp(140)
        ).coerceAtLeast(context.vdDp(320))
        return WindowManager.LayoutParams(
            width,
            height,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "VdOverlayPanel"
            x = ((metrics.widthPixels - width) / 2).coerceAtLeast(0)
            y = ((metrics.heightPixels - height) / 2).coerceAtLeast(0)
        }
    }

    private fun updatePanelSize(active: VirtualDisplayHost.Session?) {
        val context = windowContext ?: return
        val params = panelParams ?: return
        val metrics = displayMetrics()
        if (panelFullScreen) {
            params.width = metrics.widthPixels
            params.height = metrics.heightPixels
            params.x = 0
            params.y = 0
        } else if (active != null) {
            val width = minOf(metrics.widthPixels - context.vdDp(24), context.vdDp(360))
                .coerceAtLeast(context.vdDp(240))
            val height = minOf(
                (width.toFloat() * active.height / active.width).toInt(),
                metrics.heightPixels - context.vdDp(140)
            ).coerceAtLeast(context.vdDp(320))
            params.width = width
            params.height = height
            params.x = ((metrics.widthPixels - width) / 2).coerceAtLeast(0)
            params.y = ((metrics.heightPixels - height) / 2).coerceAtLeast(0)
        }
        panel?.let {
            if (it.parent != null) {
                runCatching { windowManager?.updateViewLayout(it, params) }
                    .onFailure { Log.w(TAG, "panel resize failed", it) }
            }
        }
    }

    private fun addView(view: View, params: WindowManager.LayoutParams): Boolean {
        return try {
            windowManager?.addView(view, params)
            true
        } catch (error: Exception) {
            Log.w(TAG, "overlay add failed: " + error.javaClass.simpleName, error)
            false
        }
    }

    private fun removeView(view: View) {
        runCatching { windowManager?.removeViewImmediate(view) }
            .onFailure { Log.w(TAG, "overlay remove failed", it) }
    }

    private fun fail(message: String) {
        lastError = message
        onError(message)
    }

    companion object {
        private const val TAG = "VdOverlayWindow"
    }
}

private class VdBubbleView(context: Context, diameter: Int) : TextView(context) {
    init {
        text = "副"
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 20f
        setTypeface(typeface, Typeface.BOLD)
        isClickable = true
        contentDescription = "副屏悬浮标"
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF1A73E8.toInt())
            setStroke(context.vdDp(1), 0x66FFFFFF)
        }
        elevation = context.vdDp(6).toFloat()
        layoutParams = LinearLayout.LayoutParams(diameter, diameter)
    }
}

private class VdPanelView(
    context: Context,
    private val onMinimize: () -> Unit,
    private val onRetry: () -> Unit,
    private val onOpenUrl: () -> Unit,
    private val onScreenshot: () -> Unit,
    private val onWindows: () -> Unit,
    private val onFullScreen: () -> Unit,
    private val onSendText: (String) -> Unit,
    private val onPaste: () -> Unit,
    private val onStop: () -> Unit
) : LinearLayout(context) {

    val preview: VdPreviewView
    private val titleView: TextView
    private val statusView: TextView
    private val inputView: EditText

    init {
        orientation = VERTICAL
        setPadding(context.vdDp(10), context.vdDp(8), context.vdDp(10), context.vdDp(8))
        background = GradientDrawable().apply {
            cornerRadius = context.vdDp(20).toFloat()
            setColor(0xF0202124.toInt())
            setStroke(context.vdDp(1), 0x66FFFFFF)
        }
        clipToOutline = true

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleView = TextView(context).apply {
            text = "副屏"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(context.vdDp(6), context.vdDp(4), context.vdDp(6), context.vdDp(4))
        }
        val open = action("网页", onOpenUrl)
        val retry = action("重试", onRetry)
        val screenshot = action("截图", onScreenshot)
        val windows = action("窗口", onWindows)
        val fullscreen = action("全屏", onFullScreen)
        val minimize = action("收起", onMinimize)
        val stop = action("停止", onStop)
        header.addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(open)
        header.addView(retry)
        header.addView(screenshot)
        header.addView(windows)
        header.addView(fullscreen)
        header.addView(minimize)
        header.addView(stop)

        statusView = TextView(context).apply {
            setTextColor(0xFFB8C0CC.toInt())
            textSize = 11f
            setPadding(context.vdDp(6), 0, context.vdDp(6), context.vdDp(6))
            text = "正在准备副屏…"
        }
        preview = VdPreviewView(context).apply {
            setBackgroundColor(Color.BLACK)
        }
        inputView = EditText(context).apply {
            hint = "输入文字到副屏（可先复制后粘贴）"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            textSize = 12f
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF88919D.toInt())
            setPadding(context.vdDp(6), context.vdDp(2), context.vdDp(6), context.vdDp(2))
        }
        val send = action("发送", {
            val text = inputView.text.toString()
            if (text.isNotEmpty()) {
                onSendText(text)
                inputView.setText("")
            }
        })
        val paste = action("粘贴", onPaste)
        val inputBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.vdDp(6), context.vdDp(2), context.vdDp(6), context.vdDp(2))
        }
        inputBar.addView(inputView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        inputBar.addView(send)
        inputBar.addView(paste)
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(statusView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(inputBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun setStatus(value: String) {
        statusView.text = value
    }

    fun setDisplaySize(width: Int, height: Int) {
        preview.setDisplaySize(width, height)
    }

    fun setFrame(bitmap: android.graphics.Bitmap) {
        preview.setFrame(bitmap)
    }

    fun setFramePlaceholder() {
        preview.setFramePlaceholder()
    }

    private fun action(label: String, run: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(context.vdDp(8), context.vdDp(6), context.vdDp(8), context.vdDp(6))
            isClickable = true
            setOnClickListener { run() }
        }
}

private fun Context.vdDp(value: Int): Int =
    (value * resources.displayMetrics.density + 0.5f).toInt()
