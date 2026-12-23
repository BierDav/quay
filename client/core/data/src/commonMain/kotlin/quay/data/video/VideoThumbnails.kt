package quay.data.video

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException

/**
 * A small picture of a video as it is from [startMs] until [endMs]: the [width] × [height] pixels at [x], [y] of the
 * sheet at [sheetUrl], which holds those of the next minutes too.
 */
data class VideoThumbnail(
    val startMs: Long,
    val endMs: Long,
    val sheetUrl: String,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
) {
    val aspect: Float get() = width.toFloat() / height
}

/** A video's [thumbnails], in order. The server makes them some seconds apart, once a video is packaged. */
class VideoThumbnails(val thumbnails: List<VideoThumbnail>) {
    /** The picture nearest before [positionMs], or the first; null when there are none at all. */
    fun at(positionMs: Long): VideoThumbnail? = thumbnails.getOrNull(indexAt(positionMs))

    /** The first picture that shows nothing from before [positionMs]; null when none does. */
    fun after(positionMs: Long): VideoThumbnail? = thumbnails.firstOrNull { it.startMs >= positionMs }

    private fun indexAt(positionMs: Long): Int {
        val index = thumbnails.binarySearchBy(positionMs) { it.startMs }
        // Between two, binarySearch says where it would go: after the one that shows it.
        return (if (index >= 0) index else -index - 2).coerceAtLeast(0)
    }

    internal companion object {
        /** Reads the WebVTT index at [url]: a cue for each picture, its text naming the sheet and the part of it. */
        fun parse(vtt: String, url: String): VideoThumbnails? {
            val directory = url.substringBefore('?').substringBeforeLast('/')
            val lines = vtt.lines()
            val found = lines.mapIndexedNotNull { index, line ->
                val times = CUE.matchEntire(line.trim()) ?: return@mapIndexedNotNull null
                val part =
                    PART.matchEntire(lines.getOrNull(index + 1).orEmpty().trim()) ?: return@mapIndexedNotNull null
                val (sheet, x, y, width, height) = part.destructured
                VideoThumbnail(
                    startMs = times.groupValues[1].timestampMs(),
                    endMs = times.groupValues[2].timestampMs(),
                    sheetUrl = "$directory/$sheet",
                    x = x.toInt(),
                    y = y.toInt(),
                    width = width.toInt(),
                    height = height.toInt(),
                ).takeIf { it.width > 0 && it.height > 0 }
            }
            return VideoThumbnails(found.sortedBy { it.startMs }).takeIf { found.isNotEmpty() }
        }

        private val CUE = Regex("""([\d:.]+)\s+-->\s+([\d:.]+).*""")
        private val PART = Regex("""([\w.-]+)#xywh=(\d+),(\d+),(\d+),(\d+)""")

        /** `01:02:03.500` or `02:03.500` in milliseconds. */
        private fun String.timestampMs(): Long {
            val seconds = substringBefore('.').split(':').fold(0L) { sum, part ->
                sum * 60 + (part.toLongOrNull() ?: 0)
            }
            return seconds * 1_000 + substringAfter('.', "0").padEnd(3, '0').take(3).toLong()
        }
    }
}

/**
 * The thumbnails of the video streaming from [streamUrl], which the server keeps beside its playlists; null without
 * any, as for a video still being packaged, or when they can't be had now.
 */
internal suspend fun HttpClient.videoThumbnails(streamUrl: String): VideoThumbnails? = try {
    val url = streamUrl.substringBefore('?').substringBeforeLast('/') + "/thumbnails.vtt"
    val answer = get(url)
    if (answer.status.isSuccess()) VideoThumbnails.parse(answer.bodyAsText(), url) else null
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
