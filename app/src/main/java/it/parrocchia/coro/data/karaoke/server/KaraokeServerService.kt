package it.parrocchia.coro.data.karaoke.server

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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import it.parrocchia.coro.MainActivity
import it.parrocchia.coro.R

/**
 * Foreground Service `dataSync` che mantiene attivo il server Karaoke Wi-Fi locale
 * anche tra un canto e l'altro o quando lo schermo si attenua.
 */
class KaraokeServerService : Service() {

    private var isForegroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                isForegroundStarted = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_FROM_NOTIFICATION -> {
                onStopRequestedCallback?.invoke()
                return START_NOT_STICKY
            }
            else -> {
                val connected = intent?.getIntExtra(EXTRA_CONNECTED_COUNT, 0) ?: 0
                val isBlackout = intent?.getBooleanExtra(EXTRA_IS_BLACKOUT, false) ?: false
                val joinUrl = intent?.getStringExtra(EXTRA_JOIN_URL).orEmpty()
                publishNotification(connected, isBlackout, joinUrl)
            }
        }
        return START_NOT_STICKY
    }

    private fun publishNotification(connectedCount: Int, isBlackout: Boolean, joinUrl: String) {
        ensureChannel()
        val notification = buildNotification(connectedCount, isBlackout, joinUrl)
        if (!isForegroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundStarted = true
        } else {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.karaoke_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.karaoke_channel_desc)
                setSound(null, null)
                enableVibration(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        connectedCount: Int,
        isBlackout: Boolean,
        joinUrl: String
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, KaraokeServerService::class.java).apply {
            action = ACTION_STOP_FROM_NOTIFICATION
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusText = buildString {
            if (isBlackout) {
                append("Schermi oscurati")
            } else {
                append("Attivo")
            }
            append(" · $connectedCount connessi")
            if (joinUrl.isNotBlank()) {
                append(" · $joinUrl")
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Karaoke Live")
            .setContentText(statusText)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Ferma",
                stopPendingIntent
            )
            .build()
    }

    companion object {
        const val CHANNEL_ID = "coro_karaoke_server"
        const val NOTIFICATION_ID = 2002
        const val ACTION_START = "it.parrocchia.coro.karaoke.START"
        const val ACTION_UPDATE = "it.parrocchia.coro.karaoke.UPDATE"
        const val ACTION_STOP = "it.parrocchia.coro.karaoke.STOP"
        const val ACTION_STOP_FROM_NOTIFICATION = "it.parrocchia.coro.karaoke.STOP_FROM_NOTIFICATION"
        const val EXTRA_CONNECTED_COUNT = "extra_connected_count"
        const val EXTRA_IS_BLACKOUT = "extra_is_blackout"
        const val EXTRA_JOIN_URL = "extra_join_url"

        @Volatile
        private var onStopRequestedCallback: (() -> Unit)? = null

        fun registerStopCallback(callback: (() -> Unit)?) {
            onStopRequestedCallback = callback
        }

        fun start(context: Context, connectedCount: Int, isBlackout: Boolean, joinUrl: String) {
            val intent = Intent(context, KaraokeServerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CONNECTED_COUNT, connectedCount)
                putExtra(EXTRA_IS_BLACKOUT, isBlackout)
                putExtra(EXTRA_JOIN_URL, joinUrl)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun update(context: Context, connectedCount: Int, isBlackout: Boolean, joinUrl: String) {
            val intent = Intent(context, KaraokeServerService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_CONNECTED_COUNT, connectedCount)
                putExtra(EXTRA_IS_BLACKOUT, isBlackout)
                putExtra(EXTRA_JOIN_URL, joinUrl)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, KaraokeServerService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
