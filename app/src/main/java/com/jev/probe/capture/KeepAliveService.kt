package com.jev.probe.capture

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.jev.probe.MainActivity
import com.jev.probe.R
import com.jev.probe.core.AssistantSession
import com.jev.probe.core.Prefs

/**
 * A foreground service providing notification controls and keeping the app at
 * foreground importance so MIUI/HyperOS "Greezer" does not freeze the
 * accessibility service (which otherwise dies within seconds — see P1 report).
 * Not a full fix on its own: the user must also grant autostart / no battery
 * restriction, but this holds the process while the app is set up and running.
 */
class KeepAliveService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val updateNotification = Runnable { refreshNotification(this) }
    private val sessionListener: (Boolean) -> Unit = { main.post(updateNotification) }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // Reuse the existing channel: Android preserves the user's importance/mute choice.
        val ch = NotificationChannel(CHANNEL_ID, "Jev 助手", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
        startForeground(NOTIFICATION_ID, notification(this))
        running = true
        AssistantSession.addListener(sessionListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RESTORE && Prefs(this).enabled) AssistantSession.resume()
        refreshNotification(this)
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        AssistantSession.removeListener(sessionListener)
        main.removeCallbacks(updateNotification)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "jev_keepalive"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_RESTORE = "com.jev.probe.action.RESTORE_ASSISTANT"
        @Volatile private var running = false

        private fun notification(ctx: Context): Notification {
            val enabled = Prefs(ctx).enabled
            val hidden = enabled && AssistantSession.hidden
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
            val restore = PendingIntent.getForegroundService(ctx, 1,
                Intent(ctx, KeepAliveService::class.java).setAction(ACTION_RESTORE), flags)
            val builder = Notification.Builder(ctx, CHANNEL_ID)
                .setContentTitle(if (!enabled) "Jev 助手已关闭" else if (hidden) "Jev 助手已隐藏" else "Jev 助手运行中")
                .setContentText(if (!enabled) "点击打开 Jev，开启助手"
                    else if (hidden) "点击恢复悬浮球；收起通知栏后继续使用"
                    else "点击打开 Jev，管理翻译和会话助手")
                .setSmallIcon(R.drawable.ic_notification_jev)
                .setContentIntent(if (hidden) restore else open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
            if (hidden) builder.addAction(Notification.Action.Builder(null, "恢复助手", restore).build())
            builder.addAction(Notification.Action.Builder(null, "打开 Jev", open).build())
            return builder.build()
        }

        fun notificationsEnabled(ctx: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            return nm.areNotificationsEnabled() && nm.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
        }

        /** Also repost after permission is granted or the notification was dismissed, while the service lives. */
        fun refreshNotification(ctx: Context) {
            if (!running) return
            if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, notification(ctx))
        }

        fun start(ctx: Context) {
            val i = Intent(ctx, KeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        /** Called when the accessibility service goes away: nothing left to keep alive. */
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, KeepAliveService::class.java))
        }
    }
}
