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
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import quay.data.download.DEFAULT_STREAM_CACHE_BYTES
import quay.data.download.DownloadState
import quay.data.download.DownloadStatus
import quay.data.download.HlsDownloads
import quay.data.download.SURROUND_BANDWIDTH
import quay.data.download.StreamCache
import quay.data.download.StreamTransfer
import java.io.File

private const val DOWNLOAD_CHANNEL_ID = "quay_downloads"
private const val PREFS_NAME = "quay_downloads"
private const val KEY_TRACKED_SERIES = "smart_download_series"
private const val KEY_PAUSE_METERED = "pause_on_metered"
private const val KEY_STREAM_CACHE_BYTES = "stream_cache_bytes"
private const val NOTIFY_STEP_PERCENT = 3

/** How long a network that turned unmetered keeps the CPU awake for a waiting download to start again. */
private const val NETWORK_CHANGE_WAKE_MS = 30_000L
private val FINAL_STATUSES = setOf(DownloadStatus.DONE, DownloadStatus.FAILED)

/**
 * Offline downloads and the stream cache on Android, both run by the shared engine in `core:data` as one store of
 * video files, in which downloads are the videos it keeps; this adds what is Android's own: settings, the
 * metered-network check, notifications and [DownloadService].
 */
internal object PhoneDownloads {
    private lateinit var prefs: SharedPreferences
    private val _pauseOnMetered = MutableStateFlow(true)
    val pauseOnMetered: StateFlow<Boolean> = _pauseOnMetered.asStateFlow()
    private val _streamCacheBytes = MutableStateFlow(DEFAULT_STREAM_CACHE_BYTES)
    val streamCacheBytes: StateFlow<Long> = _streamCacheBytes.asStateFlow()

    lateinit var engine: HlsDownloads
        private set

    /**
     * Every video file on this device, streamed or downloaded: what the player streams is kept up to
     * [streamCacheBytes], downloads whole; see [StreamCacheDataSource].
     */
    lateinit var streamCache: StreamCache
        private set

    /** Runs downloads one at a time and pauses them while [PhonePlayback] streams. */
    val gate get() = engine.gate

    /** Whether any download is queued or running; [DownloadService] keeps Quay alive in the background meanwhile. */
    val running get() = engine.running

    /** Whether a download is fetching now; only then does [DownloadService] keep the CPU awake. */
    val transferring get() = engine.transferring

    private val _slowConnection = MutableStateFlow(false)

    /** Whether the connection turned out too slow for surround sound ([SURROUND_BANDWIDTH]); not before it is known. */
    val slowConnection: StateFlow<Boolean> = _slowConnection.asStateFlow()

    /** Whether the default network is metered, as Android reports each change. */
    private val metered = MutableStateFlow(true)

    /** Sets up downloads and the stream cache; call once from [QuayApplication.onCreate]. */
    @androidx.annotation.OptIn(UnstableApi::class)
    fun init(app: QuayApplication) {
        prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _pauseOnMetered.value = prefs.getBoolean(KEY_PAUSE_METERED, true)
        _streamCacheBytes.value = prefs.getLong(KEY_STREAM_CACHE_BYTES, DEFAULT_STREAM_CACHE_BYTES)
        val meter = DefaultBandwidthMeter.getSingletonInstance(app)
        followBandwidth(meter)
        // Ktor handles the transfers. Media3 uses this source only as their event sender.
        val transferSource = DefaultDataSource.Factory(app).createDataSource()
        streamCache = StreamCache(
            root = Path(File(app.filesDir, "downloads").apply { mkdirs() }.path),
            scope = app.appScope,
            io = Dispatchers.IO,
            maxBytes = streamCacheBytes,
            onMediaTransfer = { url ->
                val request = DataSpec(Uri.parse(url))
                meter.onTransferStart(transferSource, request, true)
                object : StreamTransfer {
                    override fun onBytes(bytes: Int) = meter.onBytesTransferred(transferSource, request, true, bytes)
                    override fun onEnd() = meter.onTransferEnd(transferSource, request, true)
                }
            },
            surround = { playsSurround(app) },
        )
        // Before the engine reads it; it follows each change once the engine is there.
        metered.value = isNetworkMetered(app)
        engine = HlsDownloads(
            cache = streamCache,
            scope = app.appScope,
            io = Dispatchers.IO,
            streamUrl = { videoId -> app.phoneAuth.downloadStreamUrl(videoId) },
            pauseOnMetered = pauseOnMetered,
            isMetered = { isNetworkMetered(app) },
            meteredUpdates = metered,
        )
        watchMetered(app)
        // Where the stream cache was before it moved in with the downloads.
        app.appScope.launch { File(app.cacheDir, "stream").deleteRecursively() }
        app.appScope.launch { engine.refresh() }
        app.appScope.launch { engine.running.collect { if (it) DownloadService.start(app) } }
        app.appScope.launch { postNotifications(app) }
    }

    fun setPauseOnMetered(enabled: Boolean) {
        _pauseOnMetered.value = enabled
        prefs.edit().putBoolean(KEY_PAUSE_METERED, enabled).apply()
    }

    fun setStreamCacheBytes(bytes: Long) {
        _streamCacheBytes.value = bytes
        prefs.edit().putLong(KEY_STREAM_CACHE_BYTES, bytes).apply()
    }

    fun isSeriesTracked(titleId: String): Boolean = titleId in trackedSeriesIds()

    fun setSeriesTracked(titleId: String, tracked: Boolean) {
        val current = trackedSeriesIds()
        val next = if (tracked) current + titleId else current - titleId
        prefs.edit().putStringSet(KEY_TRACKED_SERIES, next).apply()
    }

    private fun trackedSeriesIds(): Set<String> = prefs.getStringSet(KEY_TRACKED_SERIES, null).orEmpty()

    private fun isNetworkMetered(context: Context): Boolean =
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true

    /**
     * Follows whether the default network is metered as Android reports it, so a download paused for an unmetered
     * network waits without a timer, and goes on as soon as Wi-Fi is there. The CPU is kept awake for a moment then,
     * until the download takes it over ([DownloadService]).
     */
    private fun watchMetered(app: QuayApplication) {
        val connectivity = app.getSystemService(ConnectivityManager::class.java) ?: return
        val wake = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quay:network-change")
            .apply { setReferenceCounted(false) }
        connectivity.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                // Asked again rather than read from the capabilities, so it means just what the check before did.
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = update()

                override fun onLost(network: Network) = update()

                private fun update() {
                    val now = connectivity.isActiveNetworkMetered
                    val was = metered.getAndUpdate { now }
                    if (was && !now && engine.running.value) wake.acquire(NETWORK_CHANGE_WAKE_MS)
                }
            },
        )
    }

    /** The playlist a finished download plays from, or null. */
    fun localPlaylistUri(videoId: String): Uri? =
        engine.localPlaylist(videoId)?.let { Uri.fromFile(File(it.toString())) }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun followBandwidth(meter: DefaultBandwidthMeter) {
        // Until enough was transferred, and again on another network, the estimate is what is usual for the network.
        var usual = meter.bitrateEstimate
        meter.addEventListener(Handler(Looper.getMainLooper())) { _, bytes, estimate ->
            if (bytes == 0L) usual = estimate
            _slowConnection.value = estimate != usual && estimate < SURROUND_BANDWIDTH
        }
    }

    /** Shows each download's progress, pauses and outcome as a notification. */
    private suspend fun postNotifications(context: Context) {
        // What each notification shows now; one listed already done or failed when Quay starts gets none.
        var shown = emptyMap<String, DownloadState>()
        engine.downloads.collect { current ->
            val next = mutableMapOf<String, DownloadState>()
            for ((videoId, state) in current) {
                val before = shown[videoId]
                val update = if (before == null) state.status !in FINAL_STATUSES else changedEnough(before, state)
                if (update) notify(context, videoId, state)
                next[videoId] = if (update || before == null) state else before
            }
            (shown.keys - current.keys).forEach { cancelNotification(context, it) }
            shown = next
        }
    }

    private fun changedEnough(before: DownloadState, after: DownloadState): Boolean = before.status != after.status ||
        ((after.progress - before.progress) * 100).toInt() >= NOTIFY_STEP_PERCENT

    private fun notify(context: Context, videoId: String, state: DownloadState) {
        if (!canPostNotifications(context)) return
        val label = state.label.ifBlank { "Video" }
        val percent = (state.progress * 100).toInt()
        val builder = NotificationCompat.Builder(context, DOWNLOAD_CHANNEL_ID)
            .setContentIntent(openAppIntent(context))
            .setOnlyAlertOnce(true)
        when (state.status) {
            DownloadStatus.DONE -> builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Downloaded $label")
                .setContentText("Ready for offline playback")
                .setAutoCancel(true)

            DownloadStatus.FAILED -> builder.setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Could not download $label")
                .setContentText(state.error)
                .setAutoCancel(true)

            else -> builder.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Downloading $label")
                .setContentText(
                    when (state.status) {
                        DownloadStatus.QUEUED -> "Waiting for the downloads before it"
                        DownloadStatus.WAITING_FOR_STREAM -> "Paused while you stream · $percent%"
                        DownloadStatus.WAITING_FOR_UNMETERED -> "Paused until you are on an unmetered network"
                        else -> "$percent%"
                    },
                )
                .setProgress(100, percent, state.status == DownloadStatus.QUEUED)
                .setOngoing(true)
        }
        notificationManager(context).notify(videoId.hashCode(), builder.build())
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

    private fun cancelNotification(context: Context, videoId: String) {
        notificationManager(context).cancel(videoId.hashCode())
    }
}
