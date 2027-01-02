package io.github.bierdav.quay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.github.bierdav.quay.shared.R
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import quay.ui.resources.Res
import quay.ui.resources.connect_open
import quay.ui.resources.connect_tv_ready

/**
 * Keeps a TV's Quay running while the screensaver or another app is in front, so its Connect stream stays open and
 * the profile's phones and computers can still pick the TV and start playback on it, like a Cast or Spotify
 * Connect receiver. [AndroidConnect] runs it while the screen is on: it starts it while Quay is in front, or when
 * the screen comes on if Android allows that then, and stops it when the screen goes off or on sign-out.
 */
class ConnectPresenceService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        val (title, text) = runBlocking { getString(Res.string.connect_open) to getString(Res.string.connect_tv_ready) }
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_MIN))
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "quay_connect"
        private const val NOTIFICATION_ID = 7412

        /** Starts it, and says whether Android allowed that; from the background it often doesn't. */
        @Suppress("TooGenericExceptionCaught") // A refused start only costs presence in the background.
        fun start(context: Context): Boolean = try {
            context.startForegroundService(Intent(context, ConnectPresenceService::class.java))
            true
        } catch (_: Exception) {
            // Started from the background (ForegroundServiceStartNotAllowedException) or not allowed at all.
            false
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ConnectPresenceService::class.java))
        }
    }
}
