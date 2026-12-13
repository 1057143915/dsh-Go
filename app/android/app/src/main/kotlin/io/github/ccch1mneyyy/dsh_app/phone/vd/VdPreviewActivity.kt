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
    private lateinit var textField: EditText
    private lateinit var status: TextView
    private lateinit var preview: VdPreviewView

    private val main = Handler(Looper.getMainLooper())
    private val alive = AtomicBoolean(false)
    @Volatile private var session: VirtualDisplayHost.Session? = null
    @Volatile private var displayId: Int = 0
    private var touchSession: DisplayOps.TouchSession? = null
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
        val inputBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 0, 12, 6)
        }
        textField = EditText(this).apply {
            hint = "输入文字到副屏（支持粘贴）"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val sendText = Button(this).apply {
            text = "输入到副屏"
            setOnClickListener { sendTextToDisplay() }
        }
        inputBar.addView(textField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputBar.addView(sendText)
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(inputBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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

    /**
     * 预览页也是副屏的可见宿主：切到后台或暂时无触摸时不释放副屏，
     * 只有用户点「关闭」或 Activity 销毁才释放，避免副屏里的任务被误杀。
     */
    private fun resetIdleClose() {
        // 保留方法调用点；副屏生命周期不在这里做自动回收。
    }

    private fun scheduleBackgroundClose() {
        // 明确禁用后台自动释放。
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
        // 不在这里释放副屏；只有显式关闭或 onDestroy 才释放。
    }

    override fun onDestroy() {
        stopPreview()
        super.onDestroy()
    }

    private fun stopPreview() {
        alive.set(false)
        closeTouchSession()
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

    override fun onTouchDown(x: Int, y: Int) {
        resetIdleClose()
        closeTouchSession()
        touchSession = DisplayOps.startTouchSession(displayId)?.also { it.down(x, y) }
    }

    override fun onTouchMove(x: Int, y: Int) {
        resetIdleClose()
        touchSession?.move(x, y)
    }

    override fun onTouchUp(x: Int, y: Int) {
        resetIdleClose()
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
        resetIdleClose()
    }

    private fun closeTouchSession() {
        touchSession?.cancel()
        touchSession?.close()
        touchSession = null
    }

    private fun sendTextToDisplay() {
        val text = textField.text.toString()
        if (text.isEmpty()) {
            status.text = "先输入文字"
            return
        }
        val id = displayId
        status.text = "正在发送文字…"
        Thread({
            val ok = DisplayOps.textOrPasteOnDisplay(applicationContext, id, text)
            runOnUiThread {
                status.text = if (ok) "已发送文字（${text.length} 字）" else "发送失败：请先在副屏里点中输入框"
                if (ok) textField.setText("")
            }
        }, "vd-preview-text").start()
    }

    companion object {
        const val EXTRA_URL = "vd_url"
        const val DEFAULT_URL = "https://api.dshapi.icu/register?aff=NKWWCNPAN49G"
        private const val IDLE_CLOSE_MS = 5 * 60 * 1000L
        private const val BACKGROUND_CLOSE_MS = 30 * 1000L
    }
}
