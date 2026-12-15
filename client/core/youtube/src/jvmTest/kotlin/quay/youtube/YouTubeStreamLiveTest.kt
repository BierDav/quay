package quay.youtube

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Resolves a real trailer against YouTube and fetches its first video segment, the way AVPlayer or ExoPlayer
 * would. It needs the network, so it only runs with `QUAY_YOUTUBE_LIVE=1`:
 *
 * `QUAY_YOUTUBE_LIVE=1 ./gradlew :core:youtube:jvmTest --tests '*LiveTest*'`
 */
class YouTubeStreamLiveTest {
    @Test
    fun `streams a public trailer`() = runBlocking {
        if (System.getenv("QUAY_YOUTUBE_LIVE") != "1") return@runBlocking
        val http = HttpClient()
        // "Avengers: Endgame" official trailer, as TMDB lists it.
        val stream = YouTubeStreamResolver(http).resolve("TcMBFSGVi1c")
        assertTrue(stream.hls, "expected the visionOS HLS manifest, got a progressive fallback")
        // Hands the manifest to a player outside the JVM (an AVPlayer check, say) without printing it.
        System.getenv("QUAY_YOUTUBE_LIVE_OUT")?.let { java.io.File(it).writeText(stream.url) }

        val master = http.get(stream.url).bodyAsText()
        val lines = master.lines()
        val variant = lines.indices.first { "RESOLUTION=1280x720" in lines[it] && "avc1" in lines[it] }
            .let { lines[it + 1] }
        val media = http.get(variant).bodyAsText()
        val segmentUrl = media.lines().first { it.isNotBlank() && !it.startsWith("#") }
        val response = http.get(segmentUrl)
        val segment = response.bodyAsBytes()
        assertTrue(response.status.isSuccess(), "segment HTTP ${response.status}")
        assertTrue(segment.size > 50_000, "segment has ${segment.size} bytes")
        assertEquals(0x47, segment[0].toInt(), "an MPEG-TS segment starts with its sync byte")
        println(
            "Resolved TcMBFSGVi1c: ${lines.count { it.startsWith("#EXT-X-STREAM-INF") }} variants; " +
                "first 720p segment ${segment.size} bytes",
        )
    }
}
