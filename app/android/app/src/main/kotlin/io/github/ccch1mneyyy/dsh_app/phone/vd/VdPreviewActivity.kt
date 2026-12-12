package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 可见副屏。
 *
 * - 复用 VirtualDisplayHost 建屏（root app_process，路线不变）；
 * - 用 VdPreviewView 显示 ImageReader 帧；
 * - 点击/滑动经 DisplayOps 注入到虚拟屏；
 * - 5 分钟无操作自动释放，切到后台 30 秒自动释放；
 * - 提供 URL 输入，默认打开用户给的网页示例。
 */
class VdPreviewActivity : Activity(), VdPreviewView.Listener {

    private lateinit var urlField: EditText
    private lateinit var status: TextView
    private lateinit var preview: VdPreviewView

    private val main = Handler(Looper.getMainLooper())
    private val alive = AtomicBoolean(false)
    @Volatile private var session: VirtualDisplayHost.Session? = null
    @Volatile private var displayId: Int = 0
    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    private var idleClose: Runnable? = null
    private var backgroundClose: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 8, 12, 6)
        }
        urlField = EditText(this).apply {
            setText(intent.getStringExtra(EXTRA_URL) ?: DEFAULT_URL)
            hint = "输入网页地址"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setSelectAllOnFocus(false)
        }
        val open = Button(this).apply {
            text = "打开网页"
            setOnClickListener { openCurrentUrl() }
        }
        val close = Button(this).apply {
            text = "关闭"
            setOnClickListener { stopAndFinish() }
        }
        bar.addView(urlField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(open)
        bar.addView(close)

        status = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 12f
            setPadding(16, 0, 16, 6)
        }
        preview = VdPreviewView(this).apply {
            listener = this@VdPreviewActivity
        }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        startPreview()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent?.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() }?.let {
            urlField.setText(it)
            openCurrentUrl()
        }
    }

    private fun startPreview() {
        if (alive.get()) return
        alive.set(true)
        status.text = "正在创建副屏…"
        Thread({
            val result = VirtualDisplayHost.ensureDisplay(applicationContext)
            val newSession = result.session
            if (!result.ok || newSession == null) {
                val failure = result.failure
                runOnUiThread {
                    alive.set(false)
                    status.text = "建屏失败：${failure?.code ?: "UNKNOWN"} ${failure?.detail ?: ""}"
                }
                return@Thread
            }
            session = newSession
            displayId = newSession.displayId
            val url = urlField.text.toString().trim()
            val opened = url.isNotEmpty() && DisplayOps.launchUrlOnVirtualDisplay(applicationContext, displayId, url)
            runOnUiThread {
                preview.setDisplaySize(newSession.width, newSession.height)
                status.text = when {
                    opened -> "副屏 ${displayId}：已打开网页；可直接点击/滑动预览"
                    url.isNotEmpty() -> "副屏 ${displayId}：网页启动失败；仍可点击/滑动"
                    else -> "副屏 ${displayId}：已创建；输入网址后点「打开网页」"
                }
                startFramePump()
                resetIdleClose()
            }
        }, "vd-preview-start").start()
    }

    private fun startFramePump() {
        val currentSession = session ?: return
        val thread = HandlerThread("vd-preview-frames").apply { start() }
        frameThread = thread
        val handler = Handler(thread.looper)
        frameHandler = handler
        val pump = object : Runnable {
            override fun run() {
                if (!alive.get()) return
                val bitmap = runCatching { currentSession.captureLatestFrame(120L) }.getOrNull()
                if (bitmap != null) {
                    runOnUiThread {
                        if (alive.get()) preview.setFrame(bitmap) else bitmap.recycle()
                    }
                }
                handler.postDelayed(this, 100L)
            }
        }
        handler.post(pump)
    }

    private fun openCurrentUrl() {
        resetIdleClose()
        val url = urlField.text.toString().trim()
        if (url.isEmpty()) {
            status.text = "先输入网页地址"
            return
        }
        if (session == null) {
            status.text = "副屏还没建好，正在重新创建…"
            if (!alive.get()) startPreview()
            return
        }
        status.text = "正在打开网页…"
        val id = displayId
        Thread({
            val ok = DisplayOps.launchUrlOnVirtualDisplay(applicationContext, id, url)
            runOnUiThread {
                status.text = if (ok) "已打开：$url" else "网页打开失败（可能没有浏览器或 root 未授权）"
            }
        }, "vd-preview-open").start()
    }

    private fun resetIdleClose() {
        idleClose?.let { main.removeCallbacks(it) }
        val runnable = Runnable {
            if (!alive.get()) return@Runnable
            status.text = "5 分钟无操作，已自动关闭副屏；点「打开网页」可重新开始"
            stopPreview()
        }
        idleClose = runnable
        main.postDelayed(runnable, IDLE_CLOSE_MS)
    }

    private fun scheduleBackgroundClose() {
        backgroundClose?.let { main.removeCallbacks(it) }
        val runnable = Runnable {
            stopPreview()
            if (!isFinishing) finish()
        }
        backgroundClose = runnable
        main.postDelayed(runnable, BACKGROUND_CLOSE_MS)
    }

    private fun cancelBackgroundClose() {
        backgroundClose?.let { main.removeCallbacks(it) }
        backgroundClose = null
    }

    override fun onStart() {
        super.onStart()
        cancelBackgroundClose()
    }

    override fun onStop() {
        super.onStop()
        if (alive.get()) scheduleBackgroundClose()
    }

    override fun onDestroy() {
        stopPreview()
        super.onDestroy()
    }

    private fun stopPreview() {
        alive.set(false)
        idleClose?.let { main.removeCallbacks(it) }
        idleClose = null
        backgroundClose?.let { main.removeCallbacks(it) }
        backgroundClose = null
        frameHandler?.removeCallbacksAndMessages(null)
        frameHandler = null
        frameThread?.quitSafely()
        frameThread = null
        runCatching { VirtualDisplayHost.release() }
        session = null
        displayId = 0
        preview.setFramePlaceholder()
    }

    private fun stopAndFinish() {
        stopPreview()
        finish()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        resetIdleClose()
        return super.dispatchTouchEvent(ev)
    }

    override fun onTap(x: Int, y: Int) {
        resetIdleClose()
        Thread({
            DisplayOps.tapOnDisplay(displayId, x, y)
        }, "vd-preview-tap").start()
    }

    override fun onSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        resetIdleClose()
        Thread({
            DisplayOps.swipeOnDisplay(displayId, x1, y1, x2, y2, durationMs)
        }, "vd-preview-swipe").start()
    }

    override fun onInteraction() {
        resetIdleClose()
    }

    companion object {
        const val EXTRA_URL = "vd_url"
        const val DEFAULT_URL = "https://api.dshapi.icu/register?aff=NKWWCNPAN49G"
        private const val IDLE_CLOSE_MS = 5 * 60 * 1000L
        private const val BACKGROUND_CLOSE_MS = 30 * 1000L
    }
}
