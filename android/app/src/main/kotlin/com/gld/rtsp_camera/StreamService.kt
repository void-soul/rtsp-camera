package com.gld.rtsp_camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log

class StreamService : Service() {
    companion object {
        private const val TAG = "StreamService"
        private const val CHANNEL_ID = "rtsp_stream"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "com.gld.rtsp_camera.STOP"
        const val ACTION_UPDATE = "com.gld.rtsp_camera.UPDATE"
        const val EXTRA_AUDIO = "audio"
        const val EXTRA_URL = "url"
        const val EXTRA_CLIENT = "client"

        /** Set by StreamManager while streaming; the notification's Stop action calls it. */
        @Volatile
        var stopListener: (() -> Unit)? = null

        fun getWifiInfo(context: Context): String {
            return try {
                val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val info: WifiInfo? = wifiManager?.connectionInfo
                val ssid = info?.ssid?.replace("\"", "") ?: ""
                if (ssid.isBlank() || ssid == "<unknown ssid>") ""
                else {
                    val rssi = info?.rssi ?: 0
                    val bars = when { rssi >= -50 -> "●●●●"; rssi >= -65 -> "●●●○"; rssi >= -75 -> "●●○○"; else -> "●○○○" }
                    "$ssid $bars"
                }
            } catch (e: Exception) { "" }
        }
    }

    private var url = ""
    private var client = ""

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Stop the whole pipeline (camera, encoders, server), not just this service
                val listener = stopListener
                if (listener != null) listener() else stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                url = intent.getStringExtra(EXTRA_URL) ?: url
                client = intent.getStringExtra(EXTRA_CLIENT) ?: ""
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification())
                return START_NOT_STICKY
            }
        }
        url = intent?.getStringExtra(EXTRA_URL) ?: url
        val withAudio = intent?.getBooleanExtra(EXTRA_AUDIO, false) ?: false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Declare only the types we actually use: on Android 14+ declaring "microphone"
                // without RECORD_AUDIO granted throws SecurityException.
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                if (withAudio) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                startForeground(NOTIFICATION_ID, buildNotification(), type)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            stopSelf()
        }
        // If the process dies the stream is gone too; do not come back as an empty service
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, StreamService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val launchPendingIntent = PendingIntent.getActivity(this, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val ctx = Utils.applyLanguage(this)
        val contentText = buildString {
            append(url.ifBlank { ctx.getString(R.string.notif_streaming) })
            if (client.isNotBlank()) append("  → $client")
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(ctx.getString(R.string.notif_title))
            .setContentText(contentText)
            .setContentIntent(launchPendingIntent)
            .addAction(android.R.drawable.ic_media_pause, ctx.getString(R.string.notif_stop), stopPendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ctx = Utils.applyLanguage(this)
            val channel = NotificationChannel(
                CHANNEL_ID, ctx.getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW
            ).apply { description = ctx.getString(R.string.notif_channel_desc) }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }
}
