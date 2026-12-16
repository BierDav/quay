package quay.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.download.DownloadGate
import quay.data.download.DownloadHttpException
import quay.data.download.retryTransient
import quay.data.model.formatDownloadSpeed
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.PlaybackRequest
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import java.util.prefs.Preferences

internal object DesktopDownloads {
    private val prefs = Preferences.userRoot().node("io/github/bierdav/quay/desktop")
    private const val KEY_TRACKED_SERIES = "smart_download_series"
    private const val KEY_PAUSE_METERED = "pause_on_metered"
    private const val METERED_RETRY_MS = 5_000L

    /** The media playlist a download started from; it marks the download's folder even before it finishes. */
    private const val SOURCE_PLAYLIST = "source.m3u8"

    /** Runs downloads one at a time and pauses them while the player streams from the server. */
    val gate = DownloadGate()

    private val _progress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val progress: StateFlow<Map<String, Float>> = _progress.asStateFlow()
    private val _speedBytesPerSec = MutableStateFlow<Map<String, Long>>(emptyMap())
    val speedBytesPerSec: StateFlow<Map<String, Long>> = _speedBytesPerSec.asStateFlow()
    private val _pauseOnMetered = MutableStateFlow(prefs.getBoolean(KEY_PAUSE_METERED, true))
    val pauseOnMetered: StateFlow<Boolean> = _pauseOnMetered.asStateFlow()
    private val _errors = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Why each failed download stopped; it stays listed, with what it got so far, until retried or removed. */
    val errors: StateFlow<Map<String, String>> = _errors.asStateFlow()
    private val _running = MutableStateFlow(false)
    private val jobs = mutableMapOf<String, Job>()

    fun setPauseOnMetered(enabled: Boolean) {
        _pauseOnMetered.value = enabled
        prefs.putBoolean(KEY_PAUSE_METERED, enabled)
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

    fun rootDir(): File {
        val home = System.getProperty("user.home").orEmpty()
        return File(home, "Library/Application Support/Quay/downloads")
    }

    private fun videoDir(videoId: String): File = File(rootDir(), videoId)

    fun localPlaylistUri(videoId: String): String? {
        val dir = videoDir(videoId)
        val flag = File(dir, "complete.flag")
        val playlist = File(dir, "local.m3u8")
        return if (flag.exists() && playlist.exists()) playlist.toURI().toString() else null
    }

    fun listDownloadedVideoIds(): List<String> {
        val dirs = rootDir().listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return dirs.filter { localPlaylistUri(it.name) != null }.map { it.name }
    }

    fun downloadedSizeBytes(videoId: String): Long =
        videoDir(videoId).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun refreshCompleted(videoIds: List<String>) {
        val done = videoIds.filter { localPlaylistUri(it) != null }
        if (done.isEmpty()) return
        _progress.update { current -> current + done.associateWith { 1f } }
    }

    fun isDownloaded(videoId: String): Boolean = localPlaylistUri(videoId) != null

    /** Whether any download is queued or running, so closing the window keeps Quay running. */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    @Suppress("TooGenericExceptionCaught") // Any failure stops the download and is shown on the Downloads page.
    fun enqueue(auth: DesktopAuth, scope: CoroutineScope, videoId: String) {
        if (isDownloaded(videoId)) {
            _progress.update { it + (videoId to 1f) }
            return
        }
        synchronized(jobs) {
            if (jobs[videoId]?.isActive == true) return
            _errors.update { it - videoId }
            _progress.update { it + (videoId to (it[videoId] ?: 0.02f)) }
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    gate.exclusive { downloadHls(auth, videoId) }
                    ensureActive() // removed meanwhile: blocking I/O does not see cancellation
                    _progress.update { it + (videoId to 1f) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    ensureActive() // a removed download failing on its deleted folder is not an error
                    // Keep what is on disk, so a retry continues where this one stopped.
                    _errors.update { it + (videoId to downloadFailureMessage(failure)) }
                } finally {
                    _speedBytesPerSec.update { it - videoId }
                    synchronized(jobs) {
                        jobs.remove(videoId, coroutineContext[Job])
                        _running.value = jobs.isNotEmpty()
                    }
                }
            }
            jobs[videoId] = job
            _running.value = true
            job.start()
        }
    }

    fun remove(videoId: String) {
        synchronized(jobs) {
            jobs.remove(videoId)?.cancel()
            _running.value = jobs.isNotEmpty()
            videoDir(videoId).deleteRecursively()
        }
        _progress.update { it - videoId }
        _speedBytesPerSec.update { it - videoId }
        _errors.update { it - videoId }
    }

    /**
     * Lists downloads that stopped before they finished, such as when Quay quit, as failed, so the
     * Downloads page shows them and they can be retried.
     */
    fun refreshInterrupted() {
        val dirs = rootDir().listFiles()?.filter { it.isDirectory } ?: return
        val stopped = dirs.filter { dir ->
            localPlaylistUri(dir.name) == null && File(dir, SOURCE_PLAYLIST).exists() &&
                synchronized(jobs) { jobs[dir.name]?.isActive != true }
        }
        if (stopped.isEmpty()) return
        _progress.update { current ->
            current + stopped.associate { dir -> dir.name to (current[dir.name] ?: partialProgress(dir)) }
        }
        _errors.update { current ->
            current + stopped.filter { it.name !in current }.associate { it.name to "Stopped before it finished" }
        }
    }

    /**
     * Suspends while a stream is playing or, if enabled, while the network is metered.
     * Returns true if it had to wait.
     */
    private suspend fun awaitAllowedNetwork(videoId: String): Boolean {
        var waited = false
        while (true) {
            val streaming = gate.activeStreams.value > 0
            if (!streaming && !(_pauseOnMetered.value && isMacNetworkMetered())) return waited
            _speedBytesPerSec.update { it - videoId }
            waited = true
            if (streaming) gate.awaitNoStream() else delay(METERED_RETRY_MS)
        }
    }

    /** Requests a fresh (expiring) playback URL and resolves the media playlist it points at. */
    private suspend fun mediaPlaylist(auth: DesktopAuth, videoId: String): Pair<URI, String> {
        val masterUrl = URI(auth.startPlayback(videoId).streamUrl)
        val masterText = fetchText(masterUrl.toString())
        val mediaUrl = resolveMediaPlaylistUrl(masterUrl, masterText)
        return mediaUrl to if (mediaUrl == masterUrl) masterText else fetchText(mediaUrl.toString())
    }

    private suspend fun downloadHls(auth: DesktopAuth, videoId: String) {
        awaitAllowedNetwork(videoId)
        var (mediaUrl, mediaText) = retryTransient(::isTransient) { mediaPlaylist(auth, videoId) }
        // Segments already on disk from an earlier try are kept while the video's playlist is the same. Under the
        // lock remove() deletes with, so a download removed meanwhile cannot bring its folder back.
        val dir = videoDir(videoId)
        val job = currentCoroutineContext()
        synchronized(jobs) {
            job.ensureActive()
            val source = File(dir, SOURCE_PLAYLIST)
            if (!source.exists() || source.readText() != mediaText) {
                dir.deleteRecursively()
                dir.mkdirs()
                source.writeText(mediaText)
            }
        }
        val lines = mediaText.lines()
        val segmentLines = lines.mapIndexedNotNull { idx, line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) idx to trimmed else null
        }
        val rewritten = lines.toMutableList()
        val total = segmentLines.size.coerceAtLeast(1)
        var startMs = System.currentTimeMillis()
        var downloadedBytes = 0L
        segmentLines.forEachIndexed { count, (lineIdx, rawRef) ->
            val ext = rawRef.substringBefore('?').substringAfterLast('.', "ts")
            val localName = "seg_${count.toString().padStart(5, '0')}.$ext"
            val destFile = File(dir, localName)
            rewritten[lineIdx] = localName
            if (destFile.exists()) return@forEachIndexed
            if (awaitAllowedNetwork(videoId)) {
                // The stream token may have expired while paused; segment names stay the same under a new token.
                mediaUrl = retryTransient(::isTransient) { mediaPlaylist(auth, videoId) }.first
                startMs = System.currentTimeMillis()
                downloadedBytes = 0L
            }
            val segUrl = mediaUrl.resolve(rawRef).toString()
            val partFile = File(dir, "$localName.part")
            retryTransient(::isTransient) { downloadFile(segUrl, partFile) }
            if (!partFile.renameTo(destFile)) throw IOException("Could not save $localName")
            currentCoroutineContext().ensureActive()
            downloadedBytes += destFile.length()
            val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            _speedBytesPerSec.update { it + (videoId to (downloadedBytes * 1000L / elapsedMs)) }
            _progress.update { it + (videoId to ((count + 1).toFloat() / total).coerceIn(0.02f, 0.99f)) }
        }
        File(dir, "local.m3u8").writeText(rewritten.joinToString("\n"))
        File(dir, "complete.flag").writeText("ok")
    }

    /** How far a stopped download got, from the segments it saved. */
    private fun partialProgress(dir: File): Float {
        val segments = File(dir, SOURCE_PLAYLIST).readLines().count { it.isNotBlank() && !it.startsWith("#") }
        val saved = dir.listFiles()?.count { it.name.startsWith("seg_") && !it.name.endsWith(".part") } ?: 0
        return (saved.toFloat() / segments.coerceAtLeast(1)).coerceIn(0.02f, 0.99f)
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
            if (conn.responseCode !in 200..299) throw DownloadHttpException(conn.responseCode)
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
            if (conn.responseCode !in 200..299) throw DownloadHttpException(conn.responseCode)
            conn.inputStream.use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
        } finally {
            conn.disconnect()
        }
    }

    private fun isTransient(failure: Throwable): Boolean =
        failure is IOException || (failure as? DownloadHttpException)?.transient == true
}

/** The reason a download stopped, as the Downloads page shows it. */
internal fun downloadFailureMessage(failure: Throwable): String = when (failure) {
    is DownloadHttpException -> when (failure.status) {
        401, 403 -> "Not allowed to download this video"
        404 -> "This video is no longer on the server"
        else -> "The server answered HTTP ${failure.status}"
    }

    is UnknownHostException, is ConnectException, is NoRouteToHostException -> "No connection to the server"

    is SocketTimeoutException -> "The server stopped answering"

    is IOException -> failure.message?.takeIf { it.isNotBlank() } ?: "The connection broke off"

    else -> failure.message?.takeIf { it.isNotBlank() } ?: "Download failed"
}

private data class DesktopDownloadItem(
    val videoId: String,
    val titleId: String?,
    val episodeId: String?,
    val titleName: String,
    val subtitle: String?,
    val imageUrl: String?,
    val progress: Float,
    val sizeBytes: Long,
)

private fun formatDesktopBytes(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) "%.1f GB".format(mb / 1024.0) else "%.0f MB".format(mb)
}

@Suppress("CyclomaticComplexMethod", "LongMethod")
@Composable
internal fun DesktopDownloadsScreen(
    store: ProfileSyncStore,
    onOpenTitle: (String) -> Unit,
    onPlay: (PlaybackRequest) -> Unit,
) {
    val progressMap by DesktopDownloads.progress.collectAsStateWithLifecycle()
    var items by remember { mutableStateOf<List<DesktopDownloadItem>>(emptyList()) }

    LaunchedEffect(Unit) {
        val onDisk = withContext(Dispatchers.IO) { DesktopDownloads.listDownloadedVideoIds() }
        DesktopDownloads.refreshCompleted(onDisk)
    }
    LaunchedEffect(progressMap, store) {
        val lang = Locale.getDefault().language
        items = withContext(Dispatchers.IO) {
            progressMap.entries.map { (videoId, prog) ->
                val row = runCatching {
                    store.session.database.titlesQueries.selectVideoById(videoId).awaitAsOneOrNull()
                }.getOrNull()
                val titleName = row?.title_name?.resolve(lang)?.takeIf { it.isNotBlank() }
                    ?: row?.original_title
                    ?: "Downloaded video"
                val epLabel = if (row?.season_number != null && row.episode_number != null) {
                    val base = "S${row.season_number} E${row.episode_number}"
                    val epName = row.episode_name?.resolve(lang)?.takeIf { it.isNotBlank() }
                    if (epName != null) "$base · $epName" else base
                } else {
                    null
                }
                val artwork = row?.still ?: row?.backdrop ?: row?.poster
                DesktopDownloadItem(
                    videoId = videoId,
                    titleId = row?.title_id,
                    episodeId = row?.episode_id,
                    titleName = titleName,
                    subtitle = epLabel,
                    imageUrl = artwork?.let { "https://image.tmdb.org/t/p/w500$it" },
                    progress = prog,
                    sizeBytes = if (prog >= 1f) DesktopDownloads.downloadedSizeBytes(videoId) else 0L,
                )
            }
        }
    }

    val active = remember(items) { items.filter { it.progress < 1f } }
    val completed = remember(items) { items.filter { it.progress >= 1f } }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Text(text = "Downloads", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        if (active.isEmpty() && completed.isEmpty()) {
            item {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DownloadDone,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(40.dp),
                    )
                    Text(text = "No downloads yet", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Download episodes from any show to watch offline.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (active.isNotEmpty()) {
            item { Text(text = "Downloading", style = MaterialTheme.typography.titleMedium) }
            items(active, key = { "a-${it.videoId}" }) { item ->
                DesktopDownloadRow(
                    item = item,
                    onClick = { item.titleId?.let(onOpenTitle) },
                    onRemove = { DesktopDownloads.remove(item.videoId) },
                )
            }
        }
        if (completed.isNotEmpty()) {
            item { Text(text = "Downloaded", style = MaterialTheme.typography.titleMedium) }
            items(completed, key = { "d-${it.videoId}" }) { item ->
                DesktopDownloadRow(
                    item = item,
                    onClick = {
                        item.titleId?.let { tid ->
                            onPlay(
                                PlaybackRequest(
                                    titleId = tid,
                                    episodeId = item.episodeId,
                                    videoId = item.videoId,
                                    title = item.titleName,
                                    subtitle = item.subtitle,
                                ),
                            )
                        }
                    },
                    onRemove = { DesktopDownloads.remove(item.videoId) },
                )
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun DesktopDownloadRow(item: DesktopDownloadItem, onClick: () -> Unit, onRemove: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier.fillMaxWidth().clip(shape).clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            modifier = Modifier.width(148.dp)
                .aspectRatio(16f / 9f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(0.75.dp, Color.White.copy(alpha = 0.14f), shape),
            contentAlignment = Alignment.Center,
        ) {
            if (item.imageUrl != null) {
                AsyncImage(
                    model = item.imageUrl,
                    contentDescription = item.titleName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (item.progress >= 1f) {
                Icon(
                    Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(30.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                item.titleName,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            item.subtitle?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.progress < 1f) {
                val speeds by DesktopDownloads.speedBytesPerSec.collectAsStateWithLifecycle()
                val speedText = formatDownloadSpeed(speeds[item.videoId] ?: 0L)
                val label = if (speedText.isNotEmpty()) {
                    "${(item.progress * 100).toInt()}% • $speedText"
                } else {
                    "${(item.progress * 100).toInt()}%"
                }
                LinearProgressIndicator(progress = {
                    item.progress.coerceIn(0f, 1f)
                }, modifier = Modifier.fillMaxWidth().height(4.dp))
                Text(label, style = MaterialTheme.typography.labelSmall)
            } else {
                val sz = formatDesktopBytes(item.sizeBytes)
                if (sz.isNotEmpty()) {
                    Text(
                        sz,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        IconButton(onClick = onRemove) {
            Icon(
                imageVector = if (item.progress < 1f) Icons.Rounded.Close else Icons.Rounded.DeleteOutline,
                contentDescription = if (item.progress < 1f) "Cancel" else "Delete",
            )
        }
    }
}
