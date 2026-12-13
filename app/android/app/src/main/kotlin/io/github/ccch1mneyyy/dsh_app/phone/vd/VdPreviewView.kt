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
 *
 * 拖动必须按真实手指过程发送：第一次移动超过阈值时先补发 DOWN，
 * 之后每个 MOVE 实时发送，最后发 UP/CANCEL。不能等抬手后压成一次 swipe，
 * 否则滑动验证码只会看到一个突然的直线手势。
 */
class VdPreviewView(context: Context) : View(context) {

    interface Listener {
        fun onTap(x: Int, y: Int)
        fun onTouchDown(x: Int, y: Int)
        fun onTouchMove(x: Int, y: Int)
        fun onTouchUp(x: Int, y: Int)
        fun onTouchCancel()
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
    private var dragging = false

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
                dragging = false
                // 拖动期间父容器不能把事件截走，否则验证码只收到半段手势。
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                lastX = event.x
                lastY = event.y
                if (!dragging) {
                    if (hypot(lastX - downX, lastY - downY) > touchSlop) {
                        val start = mapPoint(downX, downY)
                        if (start != null) {
                            dragging = true
                            listener?.onTouchDown(start.first, start.second)
                            mapPoint(lastX, lastY, clamp = true)?.let {
                                listener?.onTouchMove(it.first, it.second)
                            }
                        }
                    }
                } else {
                    mapPoint(lastX, lastY, clamp = true)?.let {
                        listener?.onTouchMove(it.first, it.second)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                lastX = event.x
                lastY = event.y
                val listener = listener ?: return true
                if (dragging) {
                    mapPoint(lastX, lastY, clamp = true)?.let {
                        listener.onTouchUp(it.first, it.second)
                    }
                } else if (event.eventTime - downAt <= 500L) {
                    // 短按仍走原来的 tap 路径，避免拖动事件流破坏普通点击。
                    mapPoint(downX, downY)?.let {
                        listener.onTap(it.first, it.second)
                    }
                } else {
                    // 长按没有移动：补成一次按住/抬起，不伪造点击。
                    mapPoint(downX, downY)?.let {
                        listener.onTouchDown(it.first, it.second)
                        listener.onTouchUp(it.first, it.second)
                    }
                }
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) listener?.onTouchCancel()
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /**
     * 把预览坐标换算成副屏像素。普通按下必须落在画面区域内才有效；
     * 移动/抬起用 clamp，手指滑出预览框时仍按最近边缘继续，不能丢最后一段。
     */
    private fun mapPoint(x: Float, y: Float, clamp: Boolean = false): Pair<Int, Int>? {
        if (dest.isEmpty() || displayWidth <= 0 || displayHeight <= 0) return null
        if (!clamp && (x < dest.left || x > dest.right || y < dest.top || y > dest.bottom)) return null
        val cx = x.coerceIn(dest.left, dest.right)
        val cy = y.coerceIn(dest.top, dest.bottom)
        val px = ((cx - dest.left) / dest.width() * displayWidth).toInt().coerceIn(0, displayWidth - 1)
        val py = ((cy - dest.top) / dest.height() * displayHeight).toInt().coerceIn(0, displayHeight - 1)
        return px to py
    }

    override fun onDetachedFromWindow() {
        frame?.recycle()
        frame = null
        super.onDetachedFromWindow()
    }
}
