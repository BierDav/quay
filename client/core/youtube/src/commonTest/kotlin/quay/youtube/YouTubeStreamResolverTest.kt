package quay.youtube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class YouTubeStreamResolverTest {
    private val serviceWorkerData = """)]}'""" + "\n" + """[["x",null,[[[""" + "null,".repeat(13) +
        """"CgtWSVNJVE9S"]]]]]"""

    private class Calls {
        val players = mutableListOf<String>()
        var visitorFetches = 0
    }

    private fun resolver(calls: Calls, player: (client: String) -> String): YouTubeStreamResolver {
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/sw.js_data" -> {
                    calls.visitorFetches++
                    respond(serviceWorkerData)
                }

                "/youtubei/v1/player" -> {
                    val body = (request.body as TextContent).text
                    val client = Regex(""""clientName":"([A-Z_]+)"""").find(body)!!.groupValues[1]
                    calls.players += "$client visitor=${request.headers["X-Goog-Visitor-Id"]}"
                    respond(player(client))
                }

                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        return YouTubeStreamResolver(HttpClient(engine), baseUrl = "https://youtube.test")
    }

    @Test
    fun `reads the visitor id from service worker data`() {
        assertEquals("CgtWSVNJVE9S", YouTubeStreamResolver.parseVisitorData(serviceWorkerData))
        assertEquals(null, YouTubeStreamResolver.parseVisitorData(")]}'\n[]"))
    }

    @Test
    fun `prefers the visionOS HLS manifest`() = runTest {
        val calls = Calls()
        val manifest = """{"hlsManifestUrl":"https://manifest.test/hls.m3u8"}"""
        val resolver = resolver(calls) { """{"playabilityStatus":{"status":"OK"},"streamingData":$manifest}""" }
        assertEquals(YouTubeStream("https://manifest.test/hls.m3u8", hls = true), resolver.resolve("TcMBFSGVi1c"))
        resolver.resolve("Way9Dexny3w")
        assertEquals(listOf("VISIONOS visitor=CgtWSVNJVE9S", "VISIONOS visitor=CgtWSVNJVE9S"), calls.players)
        assertEquals(1, calls.visitorFetches, "the visitor id is reused")
    }

    @Test
    fun `falls back to a progressive MP4 and forgets a refused visitor`() = runTest {
        val calls = Calls()
        val resolver = resolver(calls) { client ->
            if (client == "VISIONOS") {
                """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in"}}"""
            } else {
                """{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[
                    {"itag":17,"mimeType":"video/3gpp","url":"https://video.test/3gp"},
                    {"itag":18,"mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"","url":"https://video.test/18"}
                ]}}"""
            }
        }
        assertEquals(YouTubeStream("https://video.test/18", hls = false), resolver.resolve("TcMBFSGVi1c"))
        assertEquals(listOf("VISIONOS visitor=CgtWSVNJVE9S", "IOS_PRODUCER visitor=null"), calls.players)
        resolver.resolve("TcMBFSGVi1c")
        assertEquals(2, calls.visitorFetches, "a refused visitor id is not reused")
    }

    @Test
    fun `a player that rejected HLS can request MP4 first`() = runTest {
        val calls = Calls()
        val resolver = resolver(calls) {
            """{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[
                {"mimeType":"video/mp4","url":"https://video.test/18"}
            ]}}"""
        }
        val stream = resolver.resolve("testTrailer", preferProgressive = true)
        assertEquals(YouTubeStream("https://video.test/18", hls = false), stream)
        assertEquals(listOf("IOS_PRODUCER visitor=null"), calls.players)
        assertEquals(0, calls.visitorFetches)
    }

    @Test
    fun `reports videos no client can play`() = runTest {
        val calls = Calls()
        val resolver = resolver(calls) { """{"playabilityStatus":{"status":"UNPLAYABLE"}}""" }
        val failure = assertFailsWith<YouTubeUnavailableException> { resolver.resolve("TcMBFSGVi1c") }
        assertTrue("IOS_PRODUCER: playability UNPLAYABLE" in failure.message.orEmpty(), failure.message)
        assertFailsWith<YouTubeUnavailableException> { resolver.resolve("not an id") }
    }
}
