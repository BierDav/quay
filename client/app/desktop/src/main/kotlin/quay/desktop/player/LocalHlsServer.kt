package quay.desktop.player

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import quay.desktop.DesktopDownloads
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * Serves downloaded HLS episodes over loopback HTTP. AVFoundation will not play an HLS playlist
 * from a `file://` URL, so offline playback goes through `http://127.0.0.1:<port>/<videoId>/local.m3u8`.
 */
internal object LocalHlsServer {
    private const val BUFFER = 64 * 1024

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
        if (DesktopDownloads.localPlaylistUri(videoId) == null) return null
        return "http://127.0.0.1:${server.address.port}/$videoId/local.m3u8"
    }

    private fun serve(exchange: HttpExchange) {
        val file = resolve(exchange.requestURI.path)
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

    /** Maps `/<videoId>/<file>` into the downloads directory, refusing anything that could escape it. */
    private fun resolve(path: String): File? {
        val parts = path.trimStart('/').split('/')
        if (parts.size != 2 || parts.any { it.isEmpty() || it.startsWith('.') }) return null
        return File(File(DesktopDownloads.rootDir(), parts[0]), parts[1]).takeIf(File::isFile)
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
