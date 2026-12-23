package quay.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import quay.data.download.DEFAULT_STREAM_CACHE_BYTES
import quay.data.download.HlsDownloads
import quay.data.download.StreamCache
import quay.data.download.StreamUrl
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.prefs.Preferences

/**
 * Offline downloads and the stream cache on macOS, both run by the shared engine in `core:data`: one store of video
 * files, in which downloads are the videos it keeps.
 */
internal object DesktopDownloads {
    private val prefs = Preferences.userRoot().node("io/github/bierdav/quay/desktop")
    private const val KEY_TRACKED_SERIES = "smart_download_series"
    private const val KEY_PAUSE_METERED = "pause_on_metered"
    private const val KEY_STREAM_CACHE_BYTES = "stream_cache_bytes"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val auth = AtomicReference<DesktopAuth?>(null)
    private val _pauseOnMetered = MutableStateFlow(prefs.getBoolean(KEY_PAUSE_METERED, true))
    val pauseOnMetered: StateFlow<Boolean> = _pauseOnMetered.asStateFlow()
    private val _streamCacheBytes = MutableStateFlow(prefs.getLong(KEY_STREAM_CACHE_BYTES, DEFAULT_STREAM_CACHE_BYTES))
    val streamCacheBytes: StateFlow<Long> = _streamCacheBytes.asStateFlow()

    fun rootDir(): File = File(System.getProperty("user.home").orEmpty(), "Library/Application Support/Quay/downloads")

    /** Where the stream cache was before it moved in with the downloads. */
    private fun oldCacheDir(): File = File(System.getProperty("user.home").orEmpty(), "Library/Caches/Quay/stream")

    /**
     * Every video file on this Mac, streamed or downloaded: what the player streams is kept up to
     * [streamCacheBytes], downloads whole.
     */
    val streamCache = StreamCache(
        root = Path(rootDir().apply { mkdirs() }.path),
        scope = scope,
        io = Dispatchers.IO,
        maxBytes = streamCacheBytes,
        // macOS decodes Dolby Digital and Dolby Digital Plus, with Atmos, whatever the Mac plays the sound on.
        surround = { true },
    )

    val engine = HlsDownloads(
        cache = streamCache,
        scope = scope,
        io = Dispatchers.IO,
        streamUrl = { videoId ->
            val signedIn = auth.get() ?: error("Not signed in")
            signedIn.downloadStreamUrl(videoId)
        },
        pauseOnMetered = pauseOnMetered,
        isMetered = ::isMacNetworkMetered,
    )

    init {
        scope.launch { oldCacheDir().deleteRecursively() }
    }

    /** Runs downloads one at a time and pauses them while the player streams from the server. */
    val gate get() = engine.gate

    /** Whether any download is queued or running, so closing the window keeps Quay running. */
    val running get() = engine.running

    private val resumed = AtomicBoolean(false)

    /**
     * Downloads ask [signedIn] for their stream URLs. The first time, those Quay quit in the middle of carry on
     * where they stopped.
     */
    fun attach(signedIn: DesktopAuth) {
        auth.set(signedIn)
        if (resumed.compareAndSet(false, true)) scope.launch { engine.resumeInterrupted() }
    }

    fun setPauseOnMetered(enabled: Boolean) {
        _pauseOnMetered.value = enabled
        prefs.putBoolean(KEY_PAUSE_METERED, enabled)
        prefs.flush()
    }

    fun setStreamCacheBytes(bytes: Long) {
        _streamCacheBytes.value = bytes
        prefs.putLong(KEY_STREAM_CACHE_BYTES, bytes)
        prefs.flush()
    }

    fun isSeriesTracked(titleId: String): Boolean = trackedSeriesIds().contains(titleId)

    fun setSeriesTracked(titleId: String, tracked: Boolean) {
        val current = trackedSeriesIds().toMutableSet()
        if (tracked) current.add(titleId) else current.remove(titleId)
        prefs.put(KEY_TRACKED_SERIES, current.joinToString(","))
        prefs.flush()
    }

    private fun trackedSeriesIds(): Set<String> =
        prefs.get(KEY_TRACKED_SERIES, "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    private fun isMacNetworkMetered(): Boolean = runCatching {
        val out = ProcessBuilder("scutil", "--nwi")
            .redirectErrorStream(true)
            .start()
            .inputStream.bufferedReader().readText()
        out.contains("expensive", ignoreCase = true) ||
            out.contains("pdp_ip", ignoreCase = true) ||
            out.contains("iPhone", ignoreCase = true)
    }.getOrDefault(false)
}
