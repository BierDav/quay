package io.github.bierdav.quay

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.download.DownloadGate
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

private const val DOWNLOAD_CHANNEL_ID = "quay_downloads"
private const val PREFS_NAME = "quay_downloads"
private const val KEY_TRACKED_SERIES = "smart_download_series"
private const val KEY_PAUSE_METERED = "pause_on_metered"
private const val METERED_RETRY_MS = 5_000L

internal object PhoneDownloads {
    /** Runs downloads one at a time and pauses them while [PhonePlayback] streams. */
    val gate = DownloadGate()

    private val _progress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val progress: StateFlow<Map<String, Float>> = _progress.asStateFlow()
    private val _speedBytesPerSec = MutableStateFlow<Map<String, Long>>(emptyMap())
    val speedBytesPerSec: StateFlow<Map<String, Long>> = _speedBytesPerSec.asStateFlow()
    private val _pauseOnMetered = MutableStateFlow(true)
    val pauseOnMetered: StateFlow<Boolean> = _pauseOnMetered.asStateFlow()
    private val jobs = mutableMapOf<String, Job>()
    private var prefs: SharedPreferences? = null

    /** Loads persisted download settings; call once from [QuayApplication.onCreate]. */
    fun init(context: Context) {
        val loaded = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = loaded
        _pauseOnMetered.value = loaded.getBoolean(KEY_PAUSE_METERED, true)
    }

    fun setPauseOnMetered(enabled: Boolean) {
        _pauseOnMetered.value = enabled
        prefs?.edit()?.putBoolean(KEY_PAUSE_METERED, enabled)?.apply()
    }

    fun isSeriesTracked(titleId: String): Boolean = titleId in trackedSeriesIds()

    fun setSeriesTracked(titleId: String, tracked: Boolean) {
        val current = trackedSeriesIds()
        val next = if (tracked) current + titleId else current - titleId
        prefs?.edit()?.putStringSet(KEY_TRACKED_SERIES, next)?.apply()
    }

    private fun trackedSeriesIds(): Set<String> = prefs?.getStringSet(KEY_TRACKED_SERIES, null).orEmpty()

    private fun isNetworkMetered(context: Context): Boolean =
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true

    fun localPlaylistUri(context: Context, videoId: String): Uri? {
        val dir = videoDir(context, videoId)
        val flag = File(dir, "complete.flag")
        val playlist = File(dir, "local.m3u8")
        return if (flag.exists() && playlist.exists()) Uri.fromFile(playlist) else null
    }

    fun listDownloadedVideoIds(context: Context): List<String> {
        val root = File(context.filesDir, "downloads")
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return dirs.filter { localPlaylistUri(context, it.name) != null }.map { it.name }
    }

    fun downloadedSizeBytes(context: Context, videoId: String): Long {
        val dir = videoDir(context, videoId)
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun refreshCompleted(context: Context, videoIds: List<String>) {
        val done = videoIds.filter { localPlaylistUri(context, it) != null }
        if (done.isEmpty()) return
        _progress.update { current -> current + done.associateWith { 1f } }
    }

    fun isDownloaded(context: Context, videoId: String): Boolean = localPlaylistUri(context, videoId) != null

    fun enqueue(
        context: Context,
        phoneAuth: PhoneAuth,
        scope: CoroutineScope,
        videoId: String,
        label: String = "Video",
    ) {
        if (isDownloaded(context, videoId)) {
            _progress.update { it + (videoId to 1f) }
            return
        }
        if (jobs[videoId]?.isActive == true) return
        val appContext = context.applicationContext
        _progress.update { it + (videoId to 0.02f) }
        postProgressNotification(appContext, videoId, label, 2)
        jobs[videoId] = scope.launch(Dispatchers.IO) {
            try {
                gate.exclusive { downloadHls(appContext, phoneAuth, videoId, label) }
                _progress.update { it + (videoId to 1f) }
                postDoneNotification(appContext, videoId, label, succeeded = true)
            } catch (cancelled: CancellationException) {
                cancelNotification(appContext, videoId)
                throw cancelled
            } catch (_: Exception) {
                videoDir(appContext, videoId).deleteRecursively()
                _progress.update { it - videoId }
                postDoneNotification(appContext, videoId, label, succeeded = false)
            } finally {
                _speedBytesPerSec.update { it - videoId }
                jobs.remove(videoId)
            }
        }
    }

    fun remove(context: Context, videoId: String) {
        jobs.remove(videoId)?.cancel()
        cancelNotification(context.applicationContext, videoId)
        videoDir(context, videoId).deleteRecursively()
        _progress.update { it - videoId }
        _speedBytesPerSec.update { it - videoId }
    }

    /**
     * Suspends while a stream is playing or, if enabled, while the network is metered.
     * Returns true if it had to wait.
     */
    private suspend fun awaitAllowedNetwork(context: Context, videoId: String, label: String): Boolean {
        var waited = false
        var notifiedMetered = false
        while (true) {
            val streaming = gate.activeStreams.value > 0
            if (!streaming && !(_pauseOnMetered.value && isNetworkMetered(context))) return waited
            _speedBytesPerSec.update { it - videoId }
            waited = true
            if (streaming) {
                gate.awaitNoStream()
            } else {
                if (!notifiedMetered) postWaitingNotification(context, videoId, label)
                notifiedMetered = true
                delay(METERED_RETRY_MS)
            }
        }
    }

    /** Requests a fresh (expiring) playback URL and resolves the media playlist it points at. */
    private suspend fun mediaPlaylistUrl(phoneAuth: PhoneAuth, videoId: String): Pair<URI, String> {
        val masterUrl = URI(phoneAuth.startPlayback(videoId).streamUrl)
        val masterText = fetchText(masterUrl.toString())
        val mediaUrl = resolveMediaPlaylistUrl(masterUrl, masterText)
        return mediaUrl to if (mediaUrl == masterUrl) masterText else fetchText(mediaUrl.toString())
    }

    private suspend fun downloadHls(context: Context, phoneAuth: PhoneAuth, videoId: String, label: String) {
        awaitAllowedNetwork(context, videoId, label)
        val dir = videoDir(context, videoId).apply {
            deleteRecursively()
            mkdirs()
        }
        var (mediaUrl, mediaText) = mediaPlaylistUrl(phoneAuth, videoId)
        val lines = mediaText.lines()
        val segmentLines = lines.mapIndexedNotNull { idx, line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) idx to trimmed else null
        }
        val rewritten = lines.toMutableList()
        val total = segmentLines.size.coerceAtLeast(1)
        var startMs = System.currentTimeMillis()
        var downloadedBytes = 0L
        var lastNotifiedPct = 2
        segmentLines.forEachIndexed { count, (lineIdx, rawRef) ->
            if (awaitAllowedNetwork(context, videoId, label)) {
                // The stream token may have expired while paused; segment names stay the same under a new token.
                mediaUrl = mediaPlaylistUrl(phoneAuth, videoId).first
                startMs = System.currentTimeMillis()
                downloadedBytes = 0L
            }
            val segUrl = mediaUrl.resolve(rawRef).toString()
            val ext = rawRef.substringBefore('?').substringAfterLast('.', "ts")
            val localName = "seg_${count.toString().padStart(5, '0')}.$ext"
            val destFile = File(dir, localName)
            downloadFile(segUrl, destFile)
            downloadedBytes += destFile.length()
            val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            _speedBytesPerSec.update { it + (videoId to (downloadedBytes * 1000L / elapsedMs)) }
            rewritten[lineIdx] = localName
            val fraction = ((count + 1).toFloat() / total).coerceIn(0.02f, 0.99f)
            _progress.update { it + (videoId to fraction) }
            val pct = (fraction * 100).toInt()
            if (pct - lastNotifiedPct >= 3 || count + 1 == total) {
                lastNotifiedPct = pct
                postProgressNotification(context, videoId, label, pct)
            }
        }
        File(dir, "local.m3u8").writeText(rewritten.joinToString("\n"))
        File(dir, "complete.flag").writeText("ok")
    }

    private fun canPostNotifications(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

    private fun notificationManager(context: Context): NotificationManager {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(DOWNLOAD_CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(channel)
        return nm
    }

    private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun postProgressNotification(context: Context, videoId: String, label: String, percent: Int) {
        if (!canPostNotifications(context)) return
        val notification = NotificationCompat.Builder(context, DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading $label")
            .setContentText("$percent%")
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(context))
            .build()
        notificationManager(context).notify(videoId.hashCode(), notification)
    }

    private fun postWaitingNotification(context: Context, videoId: String, label: String) {
        if (!canPostNotifications(context)) return
        val notification = NotificationCompat.Builder(context, DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading $label")
            .setContentText("Paused until you are on an unmetered network")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(context))
            .build()
        notificationManager(context).notify(videoId.hashCode(), notification)
    }

    private fun postDoneNotification(context: Context, videoId: String, label: String, succeeded: Boolean) {
        if (!canPostNotifications(context)) return
        val notification = NotificationCompat.Builder(context, DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(
                if (succeeded) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error,
            )
            .setContentTitle(if (succeeded) "Downloaded $label" else "Download failed")
            .setContentText(if (succeeded) "Ready for offline playback" else label)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .build()
        notificationManager(context).notify(videoId.hashCode(), notification)
    }

    private fun cancelNotification(context: Context, videoId: String) {
        notificationManager(context).cancel(videoId.hashCode())
    }

    private fun resolveMediaPlaylistUrl(baseUrl: URI, playlistText: String): URI {
        val lines = playlistText.lines()
        if (lines.none { it.startsWith("#EXT-X-STREAM-INF") }) return baseUrl
        var bestBandwidth = -1L
        var bestRef: String? = null
        for (i in lines.indices) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                val bw = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val next = lines.drop(i + 1).firstOrNull {
                    it.trim().isNotEmpty() && !it.trim().startsWith("#")
                }?.trim()
                if (next != null && bw >= bestBandwidth) {
                    bestBandwidth = bw
                    bestRef = next
                }
            }
        }
        return if (bestRef != null) baseUrl.resolve(bestRef) else baseUrl
    }

    private suspend fun fetchText(url: String): String = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
        }
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadFile(url: String, dest: File) = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
        }
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            conn.inputStream.use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
        } finally {
            conn.disconnect()
        }
    }

    private fun videoDir(context: Context, videoId: String): File = File(File(context.filesDir, "downloads"), videoId)
}
