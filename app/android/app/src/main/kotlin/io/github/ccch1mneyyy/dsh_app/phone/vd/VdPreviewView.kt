package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.hypot
import kotlin.math.min

/**
 * 可见副屏窗口：只负责把 VirtualDisplayHost 的 ImageReader 帧画在屏幕上，
 * 并把手指位置换算成虚拟屏像素坐标交给 VdPreviewActivity 注入。
 *
 * 这块 View 不自己调 createVirtualDisplay，也不把触摸直接塞给 Surface；
 * 虚拟屏没有物理触摸设备，必须由 DisplayOps 用 `input -d` 注入。
 */
class VdPreviewView(context: Context) : View(context) {

    interface Listener {
        fun onTap(x: Int, y: Int)
        fun onSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int)
        fun onInteraction()
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dest = RectF()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var frame: Bitmap? = null
    private var displayWidth = 0
    private var displayHeight = 0
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downAt = 0L

    var listener: Listener? = null

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        isFocusable = true
    }

    fun setDisplaySize(width: Int, height: Int) {
        displayWidth = width.coerceAtLeast(0)
        displayHeight = height.coerceAtLeast(0)
        invalidate()
    }

    /** UI 线程调用。frame 是 captureLatestFrame 的独立副本，View 接管并负责回收。 */
    fun setFrame(next: Bitmap) {
        val old = frame
        frame = next
        if (old !== next) old?.recycle()
        invalidate()
    }

    /** 释放当前画面，保留黑色背景。 */
    fun setFramePlaceholder() {
        frame?.recycle()
        frame = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bitmap = frame ?: return
        updateDest()
        if (!dest.isEmpty()) canvas.drawBitmap(bitmap, null, dest, paint)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateDest()
    }

    private fun updateDest() {
        if (displayWidth <= 0 || displayHeight <= 0 || width <= 0 || height <= 0) {
            dest.setEmpty()
            return
        }
        val scale = min(width.toFloat() / displayWidth, height.toFloat() / displayHeight)
        val w = displayWidth * scale
        val h = displayHeight * scale
        val left = (width - w) / 2f
        val top = (height - h) / 2f
        dest.set(left, top, left + w, top + h)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        listener?.onInteraction()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                downAt = event.eventTime
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                lastX = event.x
                lastY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                lastX = event.x
                lastY = event.y
                val dx = lastX - downX
                val dy = lastY - downY
                val listener = listener ?: return true
                if (hypot(dx, dy) <= touchSlop) {
                    mapPoint(downX, downY)?.let { listener.onTap(it.first, it.second) }
                } else {
                    val a = mapPoint(downX, downY)
                    val b = mapPoint(lastX, lastY)
                    if (a != null && b != null) {
                        val duration = (event.eventTime - downAt).toInt().coerceIn(80, 1200)
                        listener.onSwipe(a.first, a.second, b.first, b.second, duration)
                    }
                }
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                downX = 0f
                downY = 0f
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun mapPoint(x: Float, y: Float): Pair<Int, Int>? {
        if (dest.isEmpty() || displayWidth <= 0 || displayHeight <= 0) return null
        if (x < dest.left || x > dest.right || y < dest.top || y > dest.bottom) return null
        val px = ((x - dest.left) / dest.width() * displayWidth).toInt().coerceIn(0, displayWidth - 1)
        val py = ((y - dest.top) / dest.height() * displayHeight).toInt().coerceIn(0, displayHeight - 1)
        return px to py
    }

    override fun onDetachedFromWindow() {
        frame?.recycle()
        frame = null
        super.onDetachedFromWindow()
    }
}
