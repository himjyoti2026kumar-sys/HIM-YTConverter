package com.himproduction.ytconverter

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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

class DownloadForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseWakeLock()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                acquireWakeLock()
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: "YT Converter"
                val stage = intent?.getStringExtra(EXTRA_STAGE) ?: "Converting in background..."
                val percent = intent?.getIntExtra(EXTRA_PERCENT, -1) ?: -1
                val activeCount = intent?.getIntExtra(EXTRA_ACTIVE_COUNT, 1) ?: 1

                val notif = buildProgressNotification(title, stage, percent, activeCount)
                val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                }
                try {
                    ServiceCompat.startForeground(this, PROGRESS_NOTIF_ID, notif, fgType)
                } catch (_: Exception) {
                    // Fallback if OS temporarily restricts FGS transition
                }
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "YTConverter::BackgroundConversionWakeLock"
            ).apply {
                setReferenceCounted(false)
                // Safety cap of 2 hours per active batch
                acquire(2 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun buildProgressNotification(
        title: String,
        stage: String,
        percent: Int,
        activeCount: Int
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val headerTitle = if (activeCount > 1) {
            "YT Converter ($activeCount in queue)"
        } else {
            title.take(48)
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(headerTitle)
            .setContentText(stage)
            .setContentIntent(pi)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (percent in 0..100) {
            builder.setProgress(100, percent, false)
        } else {
            builder.setProgress(100, 0, true)
        }
        return builder.build()
    }

    companion object {
        const val CHANNEL_PROGRESS = "yt_converter_progress"
        const val CHANNEL_DONE = "yt_converter_done"
        private const val PROGRESS_NOTIF_ID = 4101

        private const val ACTION_UPDATE = "com.himproduction.ytconverter.ACTION_UPDATE"
        private const val ACTION_STOP = "com.himproduction.ytconverter.ACTION_STOP"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_STAGE = "stage"
        private const val EXTRA_PERCENT = "percent"
        private const val EXTRA_ACTIVE_COUNT = "active_count"

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.getNotificationChannel(CHANNEL_PROGRESS) == null) {
                    val ch = NotificationChannel(
                        CHANNEL_PROGRESS,
                        "Active Downloads",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Shows progress while YT Converter downloads in the background"
                        setShowBadge(false)
                    }
                    nm.createNotificationChannel(ch)
                }
                if (nm.getNotificationChannel(CHANNEL_DONE) == null) {
                    val chDone = NotificationChannel(
                        CHANNEL_DONE,
                        "Completed Downloads",
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = "Notifies when MP4 or MP3 files are saved to YTConverter"
                    }
                    nm.createNotificationChannel(chDone)
                }
            }
        }

        fun startOrUpdate(
            context: Context,
            title: String,
            stage: String,
            percent: Int,
            activeCount: Int
        ) {
            val intent = Intent(context, DownloadForegroundService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_STAGE, stage)
                putExtra(EXTRA_PERCENT, percent)
                putExtra(EXTRA_ACTIVE_COUNT, activeCount)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                try {
                    context.startService(intent)
                } catch (_: Exception) {
                }
            }
        }

        fun stop(context: Context) {
            try {
                val intent = Intent(context, DownloadForegroundService::class.java).apply {
                    action = ACTION_STOP
                }
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun showCompletedNotification(context: Context, filename: String, success: Boolean) {
            try {
                ensureChannels(context)
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val openIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val pi = PendingIntent.getActivity(
                    context,
                    1,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notif = NotificationCompat.Builder(context, CHANNEL_DONE)
                    .setSmallIcon(
                        if (success) android.R.drawable.stat_sys_download_done
                        else android.R.drawable.stat_notify_error
                    )
                    .setContentTitle(if (success) "Saved to Downloads/YTConverter" else "Conversion failed")
                    .setContentText(filename)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
                nm.notify((System.currentTimeMillis() % 100000).toInt() + 5000, notif)
            } catch (_: Exception) {
            }
        }
    }
}
