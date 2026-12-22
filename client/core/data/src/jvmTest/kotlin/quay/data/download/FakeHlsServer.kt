@file:Suppress("StringShouldBeRawString") // Playlists read best with their line breaks spelled out.

package quay.data.download

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.io.files.Path
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A package the way Quay's server writes it: a master playlist, a video playlist, two audio tracks and subtitles,
 * each media playlist with an fMP4 init section and [segments] six-second segments of [segmentBytes] bytes. With
 * [published] set, the package is still being made: its playlists are EVENT playlists listing that many segments,
 * and only those exist, until [publish] adds more.
 */
internal class FakeHlsServer(
    private val segments: Int = 4,
    private val segmentBytes: Int = 100,
    published: Int? = null,
) {
    val requests = ConcurrentHashMap<String, AtomicInteger>()

    /** Files that answer with this status instead of their content. */
    val failing = ConcurrentHashMap<String, Int>()

    /** Files that answer only once their gate completes, like a segment the server reads from slow storage. */
    val stalled = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /** The token in stream URLs; a URL with another token is refused as expired. */
    @Volatile var token = "token-1"

    fun masterUrl(token: String = this.token) = "https://quay.test/stream/$token/master.m3u8"

    val files = ConcurrentHashMap<String, ByteArray>()

    init {
        publish(published ?: segments, ended = published == null)
    }

    /** Publishes the first [count] segments of every rendition, and ends the playlists when [ended]. */
    fun publish(count: Int, ended: Boolean) {
        for (rendition in RENDITIONS) {
            files["init-$rendition.mp4"] = ByteArray(10) { 1 }
            for (i in 0 until count) files[segmentName(rendition, i)] = ByteArray(segmentBytes) { i.toByte() }
            files["$rendition.m3u8"] = mediaPlaylist(rendition, count, ended).encodeToByteArray()
        }
        // A package still being made gets its subtitles once it is done.
        files["master.m3u8"] = (if (ended) MASTER else LIVE_MASTER).encodeToByteArray()
        if (ended) {
            files["subtitles-0.m3u8"] = SUBTITLES.encodeToByteArray()
            files["subtitles-0.vtt"] = "WEBVTT\n".encodeToByteArray()
        }
    }

    fun segmentName(rendition: String, index: Int) = "segment-$rendition-${index.toString().padStart(6, '0')}.m4s"

    private fun mediaPlaylist(rendition: String, count: Int, ended: Boolean) = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n")
        append(if (ended) "#EXT-X-PLAYLIST-TYPE:VOD\n" else "#EXT-X-PLAYLIST-TYPE:EVENT\n")
        append("#EXT-X-MAP:URI=\"init-$rendition.mp4\"\n")
        for (i in 0 until count) append("#EXTINF:6.000000,\n${segmentName(rendition, i)}\n")
        if (ended) append("#EXT-X-ENDLIST\n")
    }

    val client = HttpClient(
        MockEngine { request ->
            val segments = request.url.encodedPath.split('/')
            val name = segments.last()
            requests.getOrPut(name) { AtomicInteger() }.incrementAndGet()
            stalled[name]?.await()
            val status = failing[name]
            when {
                segments.getOrNull(segments.size - 2) != token -> respond("", HttpStatusCode.Forbidden)
                status != null -> respond("", HttpStatusCode.fromValue(status))
                else -> files[name]?.let { respond(it, HttpStatusCode.OK) } ?: respond("", HttpStatusCode.NotFound)
            }
        },
    ) { expectSuccess = false }

    fun requestsOf(name: String) = requests[name]?.get() ?: 0

    companion object {
        val RENDITIONS = listOf("main", "audio-0", "audio-1")

        val MASTER = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="audio-0",LANGUAGE="en",DEFAULT=YES,AUTOSELECT=YES,URI="audio-0.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="audio-1",LANGUAGE="de",DEFAULT=NO,URI="audio-1.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subtitles",NAME="Track 1",LANGUAGE="en",AUTOSELECT=YES,DEFAULT=NO,FORCED=NO,URI="subtitles-0.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,CODECS="avc1.640028,mp4a.40.2",AUDIO="audio",SUBTITLES="subtitles"
            main.m3u8
        """.trimIndent() + "\n"

        /** The master playlist the server publishes while it makes the package: no subtitles yet. */
        val LIVE_MASTER = MASTER.lines().filterNot { it.contains("TYPE=SUBTITLES") }
            .joinToString("\n").replace(",SUBTITLES=\"subtitles\"", "")

        const val SUBTITLES = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:24\n#EXT-X-PLAYLIST-TYPE:VOD\n" +
            "#EXTINF:24.000,\nsubtitles-0.vtt\n#EXT-X-ENDLIST\n"

        fun tempDir(): Path = Path(Files.createTempDirectory("quay-hls").toString())
    }
}
