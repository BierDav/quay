package io.github.bierdav.quay

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

internal object PhoneDownloads {
    private val _progress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val progress: StateFlow<Map<String, Float>> = _progress.asStateFlow()
    private val jobs = mutableMapOf<String, Job>()

    fun localPlaylistUri(context: Context, videoId: String): Uri? {
        val dir = videoDir(context, videoId)
        val flag = File(dir, "complete.flag")
        val playlist = File(dir, "local.m3u8")
        return if (flag.exists() && playlist.exists()) Uri.fromFile(playlist) else null
    }

    fun refreshCompleted(context: Context, videoIds: List<String>) {
        val done = videoIds.filter { localPlaylistUri(context, it) != null }
        if (done.isEmpty()) return
        _progress.update { current -> current + done.associateWith { 1f } }
    }

    fun isDownloaded(context: Context, videoId: String): Boolean = localPlaylistUri(context, videoId) != null

    fun enqueue(context: Context, phoneAuth: PhoneAuth, scope: CoroutineScope, videoId: String) {
        if (isDownloaded(context, videoId)) {
            _progress.update { it + (videoId to 1f) }
            return
        }
        if (jobs[videoId]?.isActive == true) return
        _progress.update { it + (videoId to 0.02f) }
        jobs[videoId] = scope.launch(Dispatchers.IO) {
            try {
                downloadHls(context, phoneAuth, videoId)
                _progress.update { it + (videoId to 1f) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                videoDir(context, videoId).deleteRecursively()
                _progress.update { it - videoId }
            } finally {
                jobs.remove(videoId)
            }
        }
    }

    fun remove(context: Context, videoId: String) {
        jobs.remove(videoId)?.cancel()
        videoDir(context, videoId).deleteRecursively()
        _progress.update { it - videoId }
    }

    private suspend fun downloadHls(context: Context, phoneAuth: PhoneAuth, videoId: String) {
        val playback = phoneAuth.startPlayback(videoId)
        val dir = videoDir(context, videoId).apply {
            deleteRecursively()
            mkdirs()
        }
        val masterUrl = URI(playback.streamUrl)
        val masterText = fetchText(masterUrl.toString())
        val mediaUrl = resolveMediaPlaylistUrl(masterUrl, masterText)
        val mediaText = if (mediaUrl == masterUrl) masterText else fetchText(mediaUrl.toString())
        val lines = mediaText.lines()
        val segmentLines = lines.mapIndexedNotNull { idx, line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) idx to trimmed else null
        }
        val rewritten = lines.toMutableList()
        val total = segmentLines.size.coerceAtLeast(1)
        segmentLines.forEachIndexed { count, (lineIdx, rawRef) ->
            val segUrl = mediaUrl.resolve(rawRef).toString()
            val ext = rawRef.substringBefore('?').substringAfterLast('.', "ts")
            val localName = "seg_${count.toString().padStart(5, '0')}.$ext"
            downloadFile(segUrl, File(dir, localName))
            rewritten[lineIdx] = localName
            _progress.update { it + (videoId to ((count + 1).toFloat() / total).coerceIn(0.02f, 0.99f)) }
        }
        File(dir, "local.m3u8").writeText(rewritten.joinToString("\n"))
        File(dir, "complete.flag").writeText("ok")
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
