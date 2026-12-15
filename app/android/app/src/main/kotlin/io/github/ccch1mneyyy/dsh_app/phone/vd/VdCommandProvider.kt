package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import io.github.ccch1mneyyy.dsh_app.phone.a11y.PhoneA11yService
import org.json.JSONObject

/**
 * 副屏命令接口：给 shell / AI 一个稳定的入口，不再每次自己拼 dumpsys、input、无障碍。
 *
 * 允许 uid 0（rootd）、1000（system）和 2000（ADB shell / content call）。
 * 所有方法都返回 Bundle["json"]，值是一个 JSON 字符串。
 */
class VdCommandProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callingUid = Binder.getCallingUid()
        if (callingUid != VdContract.UID_ROOT &&
            callingUid != VdContract.UID_SYSTEM &&
            callingUid != 2000 &&
            callingUid != Process.myUid()
        ) {
            return result(JSONObject().put("ok", false).put("error", "UID_NOT_ALLOWED"))
        }
        val displayId = extras?.getString("display")?.toIntOrNull()
            ?: arg?.toIntOrNull()
            ?: VirtualDisplayHost.currentDisplayId()
        return try {
            val json = when (method) {
                "ping" -> JSONObject().put("ok", true).put("pong", true)
                "ui" -> commandUi(displayId)
                "tap_text" -> commandTapText(displayId, extras, arg)
                "status" -> commandStatus(displayId)
                "ensure" -> commandEnsure()
                "url" -> commandUrl(extras)
                "open" -> commandOpen(displayId, extras)
                "release" -> {
                    VirtualDisplayHost.release()
                    JSONObject().put("ok", true).put("released", true)
                }
                else -> JSONObject().put("ok", false).put("error", "UNKNOWN_METHOD").put("method", method)
            }
            result(json)
        } catch (error: Throwable) {
            result(JSONObject().put("ok", false).put("error", error.javaClass.simpleName).put("detail", error.message.orEmpty()))
        }
    }

    private fun commandUi(displayId: Int): JSONObject {
        val service = PhoneA11yService.instance
            ?: return JSONObject().put("ok", false).put("error", "A11Y_UNAVAILABLE")
        val tree = DisplayOps.uiTreeOnDisplay(service, displayId)
        return tree.put("ok", true)
    }

    private fun commandTapText(displayId: Int, extras: Bundle?, arg: String?): JSONObject {
        val service = PhoneA11yService.instance
            ?: return JSONObject().put("ok", false).put("error", "A11Y_UNAVAILABLE")
        val text = extras?.getString("text") ?: arg
            ?: return JSONObject().put("ok", false).put("error", "MISSING_TEXT")
        val exact = extras?.getString("exact")?.toBooleanStrictOrNull() ?: false
        return DisplayOps.tapTextOnDisplay(service, displayId, text, exact)
    }

    private fun commandStatus(displayId: Int): JSONObject {
        val service = PhoneA11yService.instance
        val active = service?.let { runCatching { DisplayOps.activeWindowOnDisplay(it, displayId) }.getOrNull() }
        val root = active?.root
        val power = context?.getSystemService(PowerManager::class.java)
        val display = context?.getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(displayId)
        return JSONObject().apply {
            put("ok", true)
            put("display_id", displayId)
            put("display_valid", display?.isValid == true)
            put("display_flags", display?.flags ?: -1)
            put("display_flags_hex", "0x" + Integer.toHexString(display?.flags ?: -1))
            put("screen_on", power?.isInteractive == true)
            put("a11y_connected", service != null)
            put("front_package", root?.packageName?.toString().orEmpty())
            put("front_class", root?.className?.toString().orEmpty())
            put("front_focused", active?.isFocused == true)
        }
    }

    private fun commandEnsure(): JSONObject {
        val ctx = context ?: return JSONObject().put("ok", false).put("error", "NO_CONTEXT")
        val result = VirtualDisplayHost.ensureDisplay(ctx)
        val session = result.session
        return if (session == null) {
            JSONObject().apply {
                put("ok", false)
                put("error", result.failure?.code ?: "ENSURE_FAILED")
                put("detail", result.failure?.detail.orEmpty())
            }
        } else {
            val url = VdOverlayService.configuredUrl(ctx)
            val opened = if (url.isNotBlank()) {
                runCatching { DisplayOps.launchUrlOnVirtualDisplay(ctx, session.displayId, url) }.getOrDefault(false)
            } else false
            JSONObject().apply {
                put("ok", true)
                put("display_id", session.displayId)
                put("width", session.width)
                put("height", session.height)
                put("display_flags", session.selfCheck?.displayFlags ?: -1)
                put("display_flags_hex", session.selfCheck?.displayFlagsHex.orEmpty())
                put("ime_policy", session.selfCheck?.imePolicyActual ?: -1)
                put("url", url)
                put("url_opened", opened)
            }
        }
    }

    private fun commandUrl(extras: Bundle?): JSONObject {
        val ctx = context ?: return JSONObject().put("ok", false).put("error", "NO_CONTEXT")
        val prefs = ctx.getSharedPreferences(VdOverlayService.PREFS, Context.MODE_PRIVATE)
        val old = prefs.getString(VdOverlayService.KEY_URL, VdPreviewActivity.DEFAULT_URL).orEmpty()
        val value = extras?.getString("url")
        if (!value.isNullOrBlank()) prefs.edit().putString(VdOverlayService.KEY_URL, value.trim()).apply()
        val current = prefs.getString(VdOverlayService.KEY_URL, VdPreviewActivity.DEFAULT_URL).orEmpty()
        return JSONObject().put("ok", true).put("url", current).put("changed", !value.isNullOrBlank() && current != old)
    }

    private fun commandOpen(displayId: Int, extras: Bundle?): JSONObject {
        val ctx = context ?: return JSONObject().put("ok", false).put("error", "NO_CONTEXT")
        val url = extras?.getString("url")?.takeIf { it.isNotBlank() }
            ?: VdOverlayService.configuredUrl(ctx)
        val opened = DisplayOps.launchUrlOnVirtualDisplay(ctx, displayId, url)
        return JSONObject().put("ok", opened).put("display_id", displayId).put("url", url)
    }

    private fun result(json: JSONObject): Bundle = Bundle().apply {
        putString("json", json.toString())
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
