package io.github.bierdav.quay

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Keeps Quay running while downloads are queued, so they go on when the app is in the background or the screen is
 * off. Without it Android stops the app's network and then the app itself soon after it leaves the screen. It
 * holds a partial wake lock (the CPU would otherwise sleep with the screen) only while a download fetches
 * ([PhoneDownloads.transferring]): one waiting for Wi-Fi or for a player lets the device sleep until the network
 * changes or the player stops. It stops once [PhoneDownloads] has nothing left to do.
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading")
            .setContentText("Quay keeps downloading in the background")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        if (wakeLock == null) {
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quay:downloads")
                .apply { setReferenceCounted(false) }
            wakeLock = lock
            scope.launch {
                PhoneDownloads.transferring.collect { fetching ->
                    if (fetching) {
                        lock.acquire()
                    } else if (lock.isHeld) {
                        lock.release()
                    }
                }
            }
            scope.launch {
                PhoneDownloads.running.first { !it }
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15 ends data-sync services after six hours a day; downloads then go on while Quay is open. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "quay_downloads"
        private const val NOTIFICATION_ID = 7413

        /** Starts it; from the background Android may refuse, and downloads then run only while Quay is open. */
        @Suppress("TooGenericExceptionCaught") // A refused start only costs downloading in the background.
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, DownloadService::class.java))
            } catch (_: Exception) {
                // Started from the background (ForegroundServiceStartNotAllowedException) or not allowed at all.
            }
        }
    }
}
