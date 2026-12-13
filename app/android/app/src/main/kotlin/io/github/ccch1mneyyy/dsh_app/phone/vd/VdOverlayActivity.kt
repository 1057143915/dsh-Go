package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import io.github.ccch1mneyyy.dsh_app.phone.a11y.PhoneA11yService

/**
 * 副屏悬浮标的控制页。
 *
 * 这里不是副屏本体的预览页：点击「开启悬浮标」后由 VdOverlayService 持有悬浮窗口；
 * 退出本页不影响悬浮标。全屏预览仍可从本页进入，用于调试和对照。
 */
class VdOverlayActivity : Activity() {

    private lateinit var urlField: EditText
    private lateinit var status: TextView
    private lateinit var toggle: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(0xFF15171A.toInt())
        }
        val title = TextView(this).apply {
            text = "副屏悬浮标"
            setTextColor(Color.WHITE)
            textSize = 24f
            gravity = Gravity.START
        }
        val hint = TextView(this).apply {
            text = "开启后主屏会保留一个可拖动的「副」悬浮标，点按展开副屏窗口；收起窗口后悬浮标仍在。"
            setTextColor(0xFFB8C0CC.toInt())
            textSize = 13f
            setPadding(0, 12, 0, 16)
        }
        urlField = EditText(this).apply {
            setText(
                getSharedPreferences(VdOverlayService.PREFS, MODE_PRIVATE)
                    .getString(VdOverlayService.KEY_URL, VdPreviewActivity.DEFAULT_URL)
            )
            setHint("副屏默认打开的网页地址")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setBackgroundColor(0xFF252A31.toInt())
            setPadding(16, 10, 16, 10)
        }
        status = TextView(this).apply {
            setTextColor(0xFFB8C0CC.toInt())
            textSize = 12f
            setPadding(0, 12, 0, 8)
        }
        toggle = Button(this).apply {
            text = "开启悬浮标"
            setOnClickListener { toggleOverlay() }
        }
        val preview = Button(this).apply {
            text = "打开全屏预览"
            setOnClickListener { openFullPreview() }
        }
        val permission = Button(this).apply {
            text = "打开悬浮窗权限设置"
            setOnClickListener { openOverlaySettings() }
        }
        root.addView(title)
        root.addView(hint)
        root.addView(urlField)
        root.addView(status)
        root.addView(toggle)
        root.addView(preview)
        root.addView(permission)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val overlay = canDrawOverlay()
        val a11y = PhoneA11yService.isConnected()
        status.text = when {
            VdOverlayService.running -> "悬浮标运行中 · 点按悬浮标打开副屏窗口"
            overlay -> "悬浮窗权限已开启，可以启动悬浮标"
            a11y -> "无障碍服务已连接，可用无障碍悬浮宿主启动"
            else -> "尚未获得悬浮窗权限；可先点下方按钮授权，或保持无障碍服务连接"
        }
        toggle.text = if (VdOverlayService.running) "停止悬浮标" else "开启悬浮标"
    }

    private fun toggleOverlay() {
        if (VdOverlayService.running) {
            VdOverlayService.stop(this)
            status.text = "已请求停止悬浮标"
            return
        }
        if (!canDrawOverlay() && !PhoneA11yService.isConnected()) {
            status.text = "需要悬浮窗权限：请在系统设置中允许「显示在其他应用上层」"
            openOverlaySettings()
            return
        }
        val url = urlField.text.toString().trim()
        getSharedPreferences(VdOverlayService.PREFS, MODE_PRIVATE)
            .edit()
            .putString(VdOverlayService.KEY_URL, url)
            .apply()
        try {
            VdOverlayService.start(this, url)
            status.text = "已请求启动悬浮标"
        } catch (error: Exception) {
            status.text = "启动失败: ${error.javaClass.simpleName}: ${error.message ?: ""}"
        }
    }

    private fun openFullPreview() {
        val url = urlField.text.toString().trim()
        startActivity(
            Intent(this, VdPreviewActivity::class.java)
                .putExtra(VdPreviewActivity.EXTRA_URL, url)
        )
    }

    private fun canDrawOverlay(): Boolean =
        runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }
            .onFailure { status.text = "无法打开悬浮窗权限设置: ${it.javaClass.simpleName}" }
    }
}
