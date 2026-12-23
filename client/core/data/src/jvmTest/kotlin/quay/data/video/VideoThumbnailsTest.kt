package quay.data.video

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import quay.data.withStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The thumbnails the server keeps beside a stream's playlists: found, read and looked up by position. */
class VideoThumbnailsTest {
    private val index = """
        WEBVTT

        00:00:00.000 --> 00:00:06.000
        thumbnails-000.jpg#xywh=0,0,320,180

        00:00:06.000 --> 00:00:12.500
        thumbnails-000.jpg#xywh=320,0,320,180

        01:00:12.500 --> 01:00:20.000
        thumbnails-001.jpg#xywh=0,180,320,180
    """.trimIndent()

    @Test
    fun `they are read from beside the stream's playlist`() {
        val asked = mutableListOf<String>()
        withStore(
            server = {
                asked += it.url.toString()
                respond(index)
            },
        ) { store ->
            val found = store.thumbnails("https://quay.example.test/stream/token/master.m3u8?start=3")
            assertEquals(listOf("https://quay.example.test/stream/token/thumbnails.vtt"), asked)
            assertEquals(3, assertNotNull(found).thumbnails.size)
            assertEquals(
                VideoThumbnail(
                    startMs = 3_612_500,
                    endMs = 3_620_000,
                    sheetUrl = "https://quay.example.test/stream/token/thumbnails-001.jpg",
                    x = 0,
                    y = 180,
                    width = 320,
                    height = 180,
                ),
                found.thumbnails.last(),
            )
        }
    }

    @Test
    fun `a video without them has none`() {
        for ((body, status) in listOf(
            "" to HttpStatusCode.NotFound,
            "WEBVTT" to HttpStatusCode.OK,
            "<html>a web app's page</html>" to HttpStatusCode.OK,
        )) {
            withStore(server = { respond(body, status) }) { store ->
                assertNull(store.thumbnails("https://quay.example.test/stream/token/master.m3u8"), "$status: $body")
            }
        }
    }

    @Test
    fun `each position has the picture that shows it`() {
        val thumbnails = assertNotNull(VideoThumbnails.parse(index, "https://quay.example.test/thumbnails.vtt"))
        assertEquals(0, thumbnails.at(0)?.startMs)
        assertEquals(0, thumbnails.at(5_999)?.startMs)
        assertEquals(6_000, thumbnails.at(6_000)?.startMs)
        assertEquals(6_000, thumbnails.at(60_000)?.startMs, "the last one before a gap")
        assertEquals(3_612_500, thumbnails.at(9_999_999)?.startMs)
        assertEquals(6_000, thumbnails.after(1)?.startMs)
        assertNull(thumbnails.after(3_612_501))
    }
}
