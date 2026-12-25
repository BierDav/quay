package quay.desktop.player

import com.sun.net.httpserver.HttpServer
import quay.data.model.Resolution
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The playlists AVPlayer gets of one resolution alone, made from the server's as they are asked for. */
class LocalHlsServerTest {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/stream/token/master.m3u8") { exchange ->
            val master = MASTER.encodeToByteArray()
            exchange.sendResponseHeaders(HttpURLConnection.HTTP_OK, master.size.toLong())
            exchange.responseBody.use { it.write(master) }
        }
        start()
    }
    private val stream = "http://127.0.0.1:${server.address.port}/stream/token"

    @AfterTest
    fun tearDown() = server.stop(0)

    @Test
    fun `a stream plays in each of its resolutions alone until it is released`() {
        val master = "$stream/master.m3u8?failover=true"
        val full = LocalHlsServer.aloneUrl("video", master, Resolution.FULL_HD, 61_500)
        val small = LocalHlsServer.aloneUrl("video", master, Resolution.HD, 0)
        assertEquals(listOf("$stream/main.m3u8"), variants(full))
        assertTrue("#EXT-X-START:TIME-OFFSET=61.500,PRECISE=YES" in lines(full), "it opens where the film stands")
        assertEquals(listOf("$stream/fallback.m3u8"), variants(small))

        // Opened again, it has another address; closing the stream before leaves it alone.
        LocalHlsServer.aloneUrl("video", "$master&again", Resolution.HD, 0)
        LocalHlsServer.releaseAlone("video", master)
        assertEquals(listOf("$stream/fallback.m3u8"), variants(small))
        LocalHlsServer.releaseAlone("video", "$master&again")
        assertEquals(HttpURLConnection.HTTP_NOT_FOUND, connection(small).responseCode)
    }

    private fun variants(url: String) = lines(url).filter { it.isNotEmpty() && !it.startsWith("#") }

    private fun lines(url: String) = connection(url).inputStream.bufferedReader().readLines()

    private fun connection(url: String) = URI(url).toURL().openConnection() as HttpURLConnection

    private companion object {
        val MASTER = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1280x720
            fallback.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=9,RESOLUTION=1920x1080
            main.m3u8
        """.trimIndent()
    }
}
