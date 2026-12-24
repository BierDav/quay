package quay.desktop.player

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import quay.data.download.HlsHttp
import quay.data.download.StreamSession
import quay.data.download.masterAlone
import quay.data.model.Resolution
import quay.desktop.DesktopDownloads
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Serves HLS to AVFoundation over loopback HTTP, which will not play an HLS playlist from a `file://` URL:
 * downloaded episodes at `/<videoId>/<file>`, and streams through the stream cache at `/stream/<videoId>/<file>`. A
 * stream AVPlayer plays straight from the server has a master playlist for each of its resolutions alone at
 * `/alone/<videoId>/<start in ms>/<resolution>.m3u8`.
 */
internal object LocalHlsServer {
    private const val BUFFER = 64 * 1024
    private const val STREAM = "stream"
    private const val ALONE = "alone"

    private val sessions = ConcurrentHashMap<String, StreamSession>()

    /** The server's master playlists by video, for [aloneUrl]. */
    private val masters = ConcurrentHashMap<String, String>()
    private val http by lazy { HlsHttp() }

    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "quay-local-hls").apply { isDaemon = true }
            }
            createContext("/") { exchange -> exchange.use(::serve) }
            start()
        }
    }

    fun playlistUrl(videoId: String): String? {
        val playlist = DesktopDownloads.engine.localPlaylist(videoId) ?: return null
        return "http://127.0.0.1:${server.address.port}/$videoId/${playlist.name}"
    }

    /** Plays [session] through the stream cache until [release]. */
    fun streamUrl(session: StreamSession): String {
        sessions[session.videoId] = session
        return "http://127.0.0.1:${server.address.port}/$STREAM/${session.videoId}/${session.entryName}"
    }

    fun release(session: StreamSession) {
        sessions.remove(session.videoId, session)
    }

    /**
     * Plays [videoId], whose master playlist is at [masterUrl], in [resolution] alone from [startMs] on, until
     * [releaseAlone].
     */
    fun aloneUrl(videoId: String, masterUrl: String, resolution: Resolution, startMs: Long): String {
        masters[videoId] = masterUrl
        return "http://127.0.0.1:${server.address.port}/$ALONE/$videoId/$startMs/${resolution.name}.m3u8"
    }

    fun releaseAlone(videoId: String, masterUrl: String) {
        masters.remove(videoId, masterUrl)
    }

    private fun serve(exchange: HttpExchange) {
        val playlist = runCatching { masterAlone(exchange.requestURI.path) }.getOrNull()
        if (playlist != null) {
            exchange.responseHeaders.add("Content-Type", contentType(".m3u8"))
            exchange.sendResponseHeaders(200, playlist.size.toLong())
            exchange.responseBody.use { it.write(playlist) }
            return
        }
        val file = runCatching { resolve(exchange.requestURI.path) }.getOrNull()
        if (file == null) {
            exchange.sendResponseHeaders(404, -1)
            return
        }
        val length = file.length()
        val range = exchange.requestHeaders.getFirst("Range")?.let { parseRange(it, length) }
        exchange.responseHeaders.add("Content-Type", contentType(file.name))
        exchange.responseHeaders.add("Accept-Ranges", "bytes")
        val (start, end) = range ?: (0L to length - 1)
        if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/$length")
        val count = end - start + 1
        exchange.sendResponseHeaders(if (range != null) 206 else 200, if (count > 0) count else -1)
        if (count > 0 && exchange.requestMethod != "HEAD") copy(file, start, count, exchange)
    }

    /** The playlist [aloneUrl] names, read from the server now; null when [path] is none. */
    private fun masterAlone(path: String): ByteArray? {
        val parts = path.trimStart('/').split('/')
        if (parts.size != 4 || parts[0] != ALONE) return null
        val url = masters[parts[1]] ?: return null
        val resolution = Resolution.valueOf(parts[3].substringBefore('.'))
        return runBlocking { http.masterAlone(url, resolution, startMs = parts[2].toLong()) }.encodeToByteArray()
    }

    /** Maps a request to a file, refusing anything that could escape the folders it serves. */
    private fun resolve(path: String): File? {
        val parts = path.trimStart('/').split('/')
        if (parts.any { it.isEmpty() || it.startsWith('.') }) return null
        return when {
            parts.size == 3 && parts[0] == STREAM -> {
                val session = sessions[parts[1]] ?: return null
                File(runBlocking { session.file(parts[2]) }.toString())
            }

            parts.size == 2 -> File(File(DesktopDownloads.rootDir(), parts[0]), parts[1]).takeIf(File::isFile)

            else -> null
        }
    }

    private fun copy(file: File, start: Long, count: Long, exchange: HttpExchange) {
        file.inputStream().use { input ->
            input.skipNBytes(start)
            val buffer = ByteArray(BUFFER)
            var left = count
            exchange.responseBody.use { output ->
                var read = 0
                while (left > 0 && read >= 0) {
                    read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (read > 0) {
                        output.write(buffer, 0, read)
                        left -= read
                    }
                }
            }
        }
    }

    private fun parseRange(header: String, length: Long): Pair<Long, Long>? {
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val start = spec.substringBefore('-').toLongOrNull()
        val end = spec.substringAfter('-').toLongOrNull()
        return when {
            start != null -> start to (end ?: (length - 1)).coerceAtMost(length - 1)
            end != null -> (length - end).coerceAtLeast(0) to length - 1
            else -> null
        }?.takeIf { (from, to) -> from in 0..to }
    }

    private fun contentType(name: String): String = when (name.substringAfterLast('.').lowercase()) {
        "m3u8" -> "application/vnd.apple.mpegurl"
        "ts" -> "video/mp2t"
        "m4s", "mp4" -> "video/mp4"
        "aac" -> "audio/aac"
        "vtt" -> "text/vtt"
        else -> "application/octet-stream"
    }
}
