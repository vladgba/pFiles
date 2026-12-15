package x.vladgba.files

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Keeps long-running file operations alive in the background with a progress notification. */
class FileOpsService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                OpProgress.cancelled = true
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIF_ID, buildNotification("Cancelling...", -1))
            }
            ACTION_STOP -> {
                running = false
                if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
                else @Suppress("DEPRECATION") stopForeground(true)
                stopSelf()
            }
            ACTION_UPDATE -> {
                // A late update after the operation ended must not revive the notification.
                if (!running) { stopSelf(); return START_NOT_STICKY }
                val text = intent.getStringExtra(EXTRA_TEXT) ?: getString(R.string.app_name)
                val percent = intent.getIntExtra(EXTRA_PERCENT, -1)
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIF_ID, buildNotification(text, percent))
            }
            else -> {
                running = true
                val text = intent?.getStringExtra(EXTRA_TEXT) ?: getString(R.string.app_name)
                val notif = buildNotification(text, -1)
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(text: String, percent: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
        if (percent >= 0) b.setProgress(100, percent.coerceIn(0, 100), false)
        else b.setProgress(0, 0, true)
        val cancelPi = PendingIntent.getService(
            this, 1,
            Intent(this, FileOpsService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        b.addAction(
            Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi).build()
        )
        return b.build()
    }

    companion object {
        private const val CHANNEL_ID = "file_ops"
        private const val NOTIF_ID = 4001
        private const val ACTION_START = "x.vladgba.files.FILE_OPS_START"
        private const val ACTION_UPDATE = "x.vladgba.files.FILE_OPS_UPDATE"
        private const val ACTION_STOP = "x.vladgba.files.FILE_OPS_STOP"
        private const val ACTION_CANCEL = "x.vladgba.files.FILE_OPS_CANCEL"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_PERCENT = "percent"
        @Volatile private var lastUpdateMs = 0L
        @Volatile private var running = false

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "File operations", NotificationManager.IMPORTANCE_LOW)
                    )
                }
            }
        }

        fun start(ctx: Context, text: String = ctx.getString(R.string.app_name)) {
            val i = Intent(ctx, FileOpsService::class.java).setAction(ACTION_START).putExtra(EXTRA_TEXT, text)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun update(ctx: Context, text: String, percent: Int) {
            if (!running) return
            val now = System.currentTimeMillis()
            if (now - lastUpdateMs < 350 && percent in 0..99) return
            lastUpdateMs = now
            val i = Intent(ctx, FileOpsService::class.java).setAction(ACTION_UPDATE)
                .putExtra(EXTRA_TEXT, text).putExtra(EXTRA_PERCENT, percent)
            ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, FileOpsService::class.java).setAction(ACTION_STOP))
        }
    }
}
