package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.view.Surface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Surface 一次性寄存表。
 *
 * 为什么不能直接传：Surface 是 Parcelable，里面含 Binder 与文件描述符，
 * Parcel.marshall() 遇到 fd 会直接抛异常，所以没法从 stdout 塞给子进程。
 * 唯一干净的通道是 binder：主进程把 Surface 挂在自己的 ContentProvider 里，
 * 子进程用 getContentProviderExternal + IContentProvider.call 取走。
 */
internal object VdSurfaceRegistry {

    private class Entry(val surface: Surface, val createdAtMs: Long = System.currentTimeMillis())

    private const val TTL_MS = 15_000L
    private val entries = ConcurrentHashMap<String, Entry>()

    fun register(surface: Surface): String {
        pruneExpired()
        val token = UUID.randomUUID().toString()
        entries[token] = Entry(surface)
        return token
    }

    fun consume(token: String): Surface? {
        pruneExpired()
        val entry = entries.remove(token) ?: return null
        if (System.currentTimeMillis() - entry.createdAtMs > TTL_MS) return null
        return entry.surface.takeIf { it.isValid }
    }

    fun unregister(token: String) {
        entries.remove(token)
    }

    private fun pruneExpired() {
        val now = System.currentTimeMillis()
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (now - item.value.createdAtMs > TTL_MS) iterator.remove()
        }
    }
}

/**
 * 只对 uid 0 / uid 1000 交出 Surface，其他 uid 一律空 Bundle。
 *
 * Manifest 里必须写 android:exported="true"，否则 app_process 子进程的
 * getContentProviderExternal 会被 Provider 未导出挡掉；安全性靠上面的 uid 校验，
 * 不靠 exported 标志。token 一次性 + 15 秒 TTL，拿到也用不了第二次。
 */
class VdSurfaceProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callingUid = Binder.getCallingUid()
        if (callingUid != VdContract.UID_ROOT && callingUid != VdContract.UID_SYSTEM) return Bundle()
        if (method != VdContract.SURFACE_METHOD) return Bundle()
        if (extras?.getInt(VdContract.EXTRA_PROTOCOL_VERSION, -1) != VdContract.PROTOCOL_VERSION) {
            return Bundle()
        }
        val surface = VdSurfaceRegistry.consume(extras.getString(VdContract.EXTRA_TOKEN).orEmpty())
        return Bundle().apply {
            putInt(VdContract.EXTRA_PROTOCOL_VERSION, VdContract.PROTOCOL_VERSION)
            if (surface != null) putParcelable(VdContract.EXTRA_SURFACE, surface)
        }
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

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
