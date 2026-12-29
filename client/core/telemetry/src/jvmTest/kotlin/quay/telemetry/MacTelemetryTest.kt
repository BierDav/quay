package quay.telemetry

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.prefs.Preferences
import java.util.zip.GZIPInputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Mac app's telemetry with Sentry's real SDK, sending to a server of the test's own. */
@OptIn(ExperimentalTestApi::class)
class MacTelemetryTest {
    /** Every line of every envelope sent. */
    private val received = CopyOnWriteArrayList<String>()
    private val sentry = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            val gzip = exchange.requestHeaders.getFirst("Content-Encoding") == "gzip"
            val body = exchange.requestBody.let { if (gzip) GZIPInputStream(it) else it }
            received += body.readBytes().decodeToString().lines()
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".encodeToByteArray()) }
        }
        start()
    }
    private val preferences = Preferences.userRoot().node("io/github/bierdav/quay/test-${UUID.randomUUID()}")

    @AfterTest
    fun stop() {
        Telemetry.use(null)
        sentry.stop(0)
        preferences.removeNode()
    }

    @Test
    fun aClickIsReplayedWithTheWindowAndTheUser() {
        val dsn = "http://key@127.0.0.1:${sentry.address.port}/1"
        preferences.put("telemetry", Json.encodeToString(TelemetryConfig("https://quay.example", dsn, "test", "1")))
        val telemetry = MacTelemetry(preferences, version = "0.1.7", replays = true)
        telemetry.setup.startSaved()
        Telemetry.user(TelemetryAccount("https://quay.example", "p-1", "Alice"))

        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            setContent {
                telemetry.Recorded(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(Color.Red))
                }
            }
            mainClock.advanceTimeBy(1_500)
            onRoot().performMouseInput { click(Offset(30f, 40f)) }
            Telemetry.problem("playback.stall", "Playback stalled", mapOf("slow" to true))
            // The recorder keeps the wall clock's time, as in the app.
            Thread.sleep(5_200)
            mainClock.advanceTimeBy(1_500)
            waitForIdle()
        }
        await { received.any { it.startsWith("{\"segment_id\":0}") } && received.any { "Playback stalled" in it } }

        val replay = json { "replay_start_timestamp" in it }
        assertEquals("quay@0.1.7", replay.text("release"))
        assertEquals("test", replay.text("environment"))
        assertEquals("p-1", replay.getValue("user").jsonObject.text("id"))
        val events = Json.parseToJsonElement(received[received.indexOf("{\"segment_id\":0}") + 1]).jsonArray
            .map { it.jsonObject }
        val image = Regex("data:image/webp;base64,([A-Za-z0-9+/=]+)").find(events.toString())
        val picture = Image.makeFromEncoded(Base64.getDecoder().decode(checkNotNull(image).groupValues[1]))
        assertEquals(WIDTH to HEIGHT, picture.width to picture.height)
        val center = Bitmap.makeFromImage(picture).getColor(WIDTH / 2, HEIGHT / 2)
        val red = (center shr 16 and 0xff) > 240 && (center and 0xff) < 15
        assertTrue(red, "the window is red: ${center.toHexString()}")
        val click = events.map { it.getValue("data").jsonObject }.single { it["type"] != null && it["x"] != null }
        assertEquals("30" to "40", click.text("x") to click.text("y"))

        // Sentry finds the replay of a report by this ID.
        val stall = received.indexOfFirst { "Playback stalled" in it }
        assertTrue(received.subList(0, stall + 1).takeLast(3).any { replay.text("replay_id") in it }, "$received")
    }

    private fun json(matches: (JsonObject) -> Boolean): JsonObject = received
        .mapNotNull { line -> runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() }
        .first(matches)

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Sentry received only: ${received.map { it.take(200) }}" }
            Thread.sleep(50)
        }
    }

    private companion object {
        const val WIDTH = 320
        const val HEIGHT = 200
    }
}
