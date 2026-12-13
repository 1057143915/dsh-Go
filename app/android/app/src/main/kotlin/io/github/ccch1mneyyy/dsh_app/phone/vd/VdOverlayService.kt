package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import io.github.ccch1mneyyy.dsh_app.R

/**
 * 副屏悬浮标的常驻 Service。
 *
 * 它只管理主进程里的悬浮窗口生命周期；真正的 VirtualDisplay 仍然由
 * VirtualDisplayHost 启动 root app_process 子进程创建，此处不调用 createVirtualDisplay。
 */
class VdOverlayService : Service() {

    private var controller: VdOverlayWindow? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopOverlay()
            return START_NOT_STICKY
        }

        val notification = buildNotification(this)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                // Service.startForeground(int, Notification, int): 3 params, API 29+;
                // only Android 14+ needs the explicit special-use type here.
                Service::class.java.getMethod(
                    "startForeground",
                    Int::class.javaPrimitiveType,
                    Notification::class.java,
                    Int::class.javaPrimitiveType
                ).invoke(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (error: Exception) {
            lastError = "START_FOREGROUND_FAILED: " + error.javaClass.simpleName
            Log.w(TAG, "startForeground failed", error)
            stopSelf()
            return START_NOT_STICKY
        }

        if (controller == null) {
            controller = VdOverlayWindow(
                appContext = this,
                onError = { message ->
                    lastError = message
                    Log.w(TAG, message)
                },
                onStopRequested = { stopSelf() }
            )
        }
        val started = controller?.start() == true
        if (!started) {
            lastError = controller?.lastError ?: "OVERLAY_START_FAILED"
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        controller?.stop()
        controller = null
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun stopOverlay() {
        running = false
        controller?.stop()
        controller = null
        stopForegroundCompat()
        stopSelf()
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    companion object {
        private const val TAG = "VdOverlayService"
        private const val CHANNEL_ID = "dsh-vd-overlay"
        private const val NOTIFICATION_ID = 3094
        /** ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, kept numeric for this project's min SDK. */
        private const val FOREGROUND_SERVICE_TYPE_SPECIAL_USE = 1 shl 30
        private const val REQUEST_OPEN = 3095
        private const val REQUEST_STOP = 3096

        const val ACTION_SHOW = "io.github.ccch1mneyyy.dsh_app.VD_OVERLAY_SHOW"
        const val ACTION_STOP = "io.github.ccch1mneyyy.dsh_app.VD_OVERLAY_STOP"

        const val PREFS = "dsh_vd_overlay"
        const val KEY_URL = "url"

        @Volatile
        var running: Boolean = false
            private set

        @Volatile
        var lastError: String? = null

        fun start(context: Context, url: String? = null) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (url != null) prefs.edit().putString(KEY_URL, url).apply()
            val intent = Intent(context, VdOverlayService::class.java).setAction(ACTION_SHOW)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, VdOverlayService::class.java).setAction(ACTION_STOP))
        }

        internal fun configuredUrl(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_URL, VdPreviewActivity.DEFAULT_URL)
                ?.trim()
                .orEmpty()

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "副屏悬浮标",
                    NotificationManager.IMPORTANCE_MIN
                ).apply { setShowBadge(false) }
            )
        }

        private fun buildNotification(context: Context): Notification {
            val open = PendingIntent.getActivity(
                context,
                REQUEST_OPEN,
                Intent(context, VdOverlayActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val stop = PendingIntent.getService(
                context,
                REQUEST_STOP,
                Intent(context, VdOverlayService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_dsh)
                .setContentTitle("副屏悬浮标")
                .setContentText("点悬浮标打开副屏窗口")
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, "停止悬浮标", stop).build())
                .build()
        }
    }
}
