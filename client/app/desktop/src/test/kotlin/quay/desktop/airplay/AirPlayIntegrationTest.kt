package quay.desktop.airplay

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Pairing and the encrypted control channel against a fake receiver: `src/test/resources/airplay/
 * fake_airplay_receiver.py`, which runs pyatv's own server-side AirPlay authentication (PIN and transient
 * pair-setup, pair-verify, HAP framing). It needs a Python with pyatv; the tests skip without one. Point
 * `QUAY_PYATV_PYTHON` at it (default `/tmp/aptest/py/bin/python3`), e.g.
 *
 *     python3 -m venv /tmp/aptest/py && /tmp/aptest/py/bin/pip install pyatv
 *     QUAY_PYATV_PYTHON=/tmp/aptest/py/bin/python3 ./gradlew :app:desktop:test --tests '*AirPlayIntegrationTest'
 */
class AirPlayIntegrationTest {
    @Test
    fun `pin pairing refuses a wrong code, saves the right one, and pair-verify reuses it`() = runBlocking {
        FakeReceiver("--pin", "1111", "--no-transient").use { fake ->
            val store = MemoryStore()
            assertFailsWith<AirPlayPairingRequired> { AirPlaySession.open(fake.receiver, store) }

            AirPlayPinPairing(fake.receiver, store).use { pairing ->
                pairing.start()
                assertFailsWith<AirPlayWrongPin> { pairing.finish("1234") }
                assertNull(store.load(fake.receiver.id))
                pairing.start()
                pairing.finish("1111")
                pairing.close()
            }
            val saved = assertNotNull(store.load(fake.receiver.id))
            assertNotNull(HapCredentials.parse(saved))

            repeat(2) {
                AirPlaySession.open(fake.receiver, store).use { session ->
                    assertEquals(AirPlayStatus(3.5, 120.0, true), session.status())
                    assertEchoes(session)
                    session.close()
                }
            }
            val stats = fake.stats(store)
            assertEquals(2L, stats["pinStarts"])
            // M1, M3 and M5 twice (wrong code stops after M3: 1 + 1 + 1 + 1 + 1).
            assertEquals(5L, stats["pairSetups"])
            // The refused transient attempt before pairing; none after, as pair-verify worked.
            assertEquals(1L, stats["transientSetups"])
        }
    }

    @Test
    fun `transient pairing needs no code and never asks the receiver to show one`() = runBlocking {
        FakeReceiver().use { fake ->
            val store = MemoryStore()
            AirPlaySession.open(fake.receiver, store).use { session ->
                assertEquals(AirPlayStatus(3.5, 120.0, true), session.status())
                assertEchoes(session)
            }
            assertNull(store.load(fake.receiver.id))
            val stats = fake.stats(store)
            assertEquals(0L, stats["pinStarts"])
            assertEquals(0L, stats["verifies"])
            // M1 and M3 of each of the two sessions.
            assertEquals(4L, stats["transientSetups"])
        }
    }

    @Test
    fun `credentials the receiver no longer accepts fall back to transient pairing`() = runBlocking {
        FakeReceiver().use { fake ->
            val store = MemoryStore()
            val stale =
                HapCredentials(ByteArray(32) { 1 }, ByteArray(32) { 2 }, "someone".toByteArray(), "me".toByteArray())
            store.save(fake.receiver.id, stale.encode())
            AirPlaySession.open(fake.receiver, store).use { session ->
                assertEquals(120.0, session.status()?.durationSeconds)
            }
            val stats = fake.stats(store)
            assertEquals(0L, stats["pinStarts"])
            assertTrue((stats["verifies"] as Long) >= 1L)
        }
    }

    @Test
    fun `play sets up the session the way receivers need and controls it`() = runBlocking {
        FakeReceiver().use { fake ->
            val store = MemoryStore()
            AirPlaySession.open(fake.receiver, store).use { session ->
                session.play("http://127.0.0.1:9/video.m3u8", 12.5)
                // Past one feedback interval, and time for the fake's timing and event requests.
                delay(2.5.seconds)
                session.pause()
                session.resume()
                session.seek(30.0)
                session.play("http://127.0.0.1:9/next.m3u8", 0.0)
                session.stop()
                session.close()
            }
            val stats = fake.stats(store)
            assertEquals(1L, stats["setups"])
            assertEquals(1L, stats["records"])
            assertEquals(
                listOf(
                    mapOf("url" to "http://127.0.0.1:9/video.m3u8", "start" to 12.5),
                    mapOf("url" to "http://127.0.0.1:9/next.m3u8", "start" to 0.0),
                ),
                stats["played"],
            )
            assertEquals(listOf("1.000000", "0.000000", "1.000000", "1.000000"), stats["rates"])
            // Refused over RTSP (as Samsung TVs do), then taken over HTTP.
            assertEquals(listOf("30.000000"), stats["scrubs"])
            assertEquals(8L, stats["setPropertyRtsp"])
            assertEquals(8L, stats["setPropertyHttp"])
            assertTrue((stats["feedbacks"] as Long) >= 1L)
            assertEquals(1L, stats["timingReplies"])
            assertEquals(1L, stats["eventAcks"])
            assertEquals(1L, stats["stops"])
            assertEquals(1L, stats["teardowns"])
        }
    }

    private suspend fun assertEchoes(session: AirPlaySession) {
        // Longer than one 1024-byte frame each way.
        val body = ByteArray(5000) { (it * 7).toByte() }
        val echo = session.request {
            it.http("POST", "/echo", body, listOf("Content-Type" to "application/octet-stream"))
        }
        assertEquals(200, echo.status)
        assertContentEquals(body, echo.body)
    }

    private class MemoryStore : AirPlayCredentialStore {
        private val saved = HashMap<String, String>()

        override fun load(receiverId: String): String? = saved[receiverId]

        override fun save(receiverId: String, credentials: String) {
            saved[receiverId] = credentials
        }

        override fun forget(receiverId: String) {
            saved.remove(receiverId)
        }
    }

    private class FakeReceiver(vararg args: String) : Closeable {
        private val process: Process
        val receiver: AirPlayReceiver

        init {
            val python = System.getenv("QUAY_PYATV_PYTHON") ?: "/tmp/aptest/py/bin/python3"
            assumeTrue("No Python with pyatv at $python", hasPyatv(python))
            val script = File.createTempFile("fake_airplay_receiver", ".py").apply { deleteOnExit() }
            script.writeBytes(
                checkNotNull(javaClass.getResourceAsStream("/airplay/fake_airplay_receiver.py")).readBytes(),
            )
            process = ProcessBuilder(listOf(python, script.path) + args)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
            val line = process.inputStream.bufferedReader().readLine()
            val port = checkNotNull(line?.removePrefix("PORT ")?.toIntOrNull()) { "Fake receiver did not start: $line" }
            receiver = AirPlayReceiver("FA:KE:00:00:00:01", "fake", "127.0.0.1", port, 1L shl 4, 0, "Fake1,1")
        }

        /** What the fake saw, read over an encrypted session of its own (transient, or the stored pairing). */
        suspend fun stats(store: AirPlayCredentialStore): Map<String, Any?> =
            AirPlaySession.open(receiver, store).use { session ->
                checkNotNull(session.request { it.http("GET", "/stats") }.plist())
            }

        override fun close() {
            process.outputStream.close()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        }

        private companion object {
            fun hasPyatv(python: String): Boolean {
                if (!File(python).canExecute()) return false
                val check = ProcessBuilder(python, "-c", "import pyatv.protocols.airplay.server_auth").start()
                return check.waitFor(30, TimeUnit.SECONDS) && check.exitValue() == 0
            }
        }
    }
}
