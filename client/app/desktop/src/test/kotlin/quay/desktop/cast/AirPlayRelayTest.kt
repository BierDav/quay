package quay.desktop.cast

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import quay.api.generated.models.ConnectPairing
import quay.api.generated.models.ConnectPlayback
import quay.desktop.airplay.AirPlayPairingRequired
import quay.desktop.airplay.AirPlayReceiver
import quay.desktop.airplay.AirPlayStatus
import quay.desktop.airplay.AirPlayWrongPin
import quay.desktop.pip.MacAirPlayTargets
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.connect.CastOutcome
import quay.ui.shared.connect.CastTarget
import quay.ui.shared.connect.ConnectReceiver
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The Mac casting to an AirPlay TV for another device's pick, over a stand-in TV. */
class AirPlayRelayTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tv = FakeTv()
    private val reports = Collections.synchronizedList(mutableListOf<ConnectPlayback?>())
    private var local: PlaybackRequest? = null
    private val resume = mutableMapOf<String, Double>()
    private val saved = Collections.synchronizedList(mutableListOf<Pair<String, AirPlayStatus>>())
    private val relay = AirPlayRelay(
        selfId = "mac",
        link = tv,
        stream = { videoId ->
            RelayStream("https://quay.example/stream/$videoId/master.m3u8?token=t", resume[videoId])
        },
        saveProgress = { request, status -> saved += request.videoId to status },
        report = { reports += it },
        takeOver = { local.also { local = null } },
        scope = scope,
        statusInterval = 20.milliseconds,
        pairingTimeout = 5.seconds,
    )

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun `only TVs that play video are offered, not this Mac's own receiver`() = runBlocking {
        tv.found = listOf(BEDROOM, SPEAKER, THIS_MAC)
        discover()
        assertEquals(listOf("bedroom-tv"), relay.shared().receivers.map { it.name })
        assertEquals(BEDROOM.id, relay.shared().receivers.single().id)
    }

    @Test
    fun `a cast plays the stream on the TV from where it was and reports it as this Mac's playback`() = runBlocking {
        discover()
        assertEquals(CastOutcome.Handled, relay.cast(BEDROOM.id, ARRIVAL.copy(startPositionSeconds = 600.0), "phone"))
        await { tv.played.isNotEmpty() }
        assertEquals("https://quay.example/stream/${ARRIVAL.videoId}/master.m3u8?token=t" to 600.0, tv.played.single())
        tv.status = AirPlayStatus(positionSeconds = 602.0, durationSeconds = 6960.0, playing = true)
        await { reports.lastOrNull()?.positionSeconds == 602.0 }
        val playback = reports.last()!!
        assertEquals(ARRIVAL.videoId, playback.videoId)
        assertFalse(playback.paused)
        assertEquals(BEDROOM.id, relay.shared().casting)
        assertNull(relay.shared().pairing)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the Mac's own bar lists each TV by name, casts there, asks the Mac's user for the code and stops`() =
        runDesktopComposeUiTest {
            tv.found = listOf(BEDROOM, SPEAKER, THIS_MAC)
            runBlocking { discover() }
            local = ARRIVAL.copy(startPositionSeconds = 600.0)
            val targets = MacCastTargets(MacAirPlayTargets(), relay)
            var listed = emptyList<CastTarget>()
            setContent { listed = targets.targets() }
            waitForIdle()
            assertEquals(listOf("bedroom-tv"), listed.map { it.name }, "each TV by its name, not one AirPlay row")
            assertFalse(listed.single().selected)

            tv.paired = false
            targets.pick(listed.single())
            waitUntil(timeoutMillis = 5_000) { relay.pairing != null }
            assertEquals("mac", relay.pairing?.`for`, "the Mac itself is asked for the code the TV shows")
            relay.pair(BEDROOM.id, tv.code)
            waitUntil(timeoutMillis = 5_000) { tv.played.isNotEmpty() }
            assertEquals(
                "https://quay.example/stream/${ARRIVAL.videoId}/master.m3u8?token=t" to 600.0,
                tv.played.single(),
                "what the Mac played goes on on the TV from where it was",
            )
            waitUntil(timeoutMillis = 5_000) { listed.single().selected }

            targets.pick(listed.single())
            waitUntil(timeoutMillis = 5_000) { relay.target == null }
            assertEquals("stop", tv.commands.last(), "picked again, the TV stops")
        }

    @Test
    fun `what the Mac plays stays on it until the TV is ready, and stays when the code is given up`() = runBlocking {
        discover()
        tv.paired = false
        local = ARRIVAL.copy(startPositionSeconds = 600.0)
        relay.cast(BEDROOM.id, next = null, from = null)
        await { relay.pairing != null }
        assertEquals(ARRIVAL.videoId, local?.videoId, "still playing on the Mac while the TV wants its code")

        relay.pair(BEDROOM.id, null)
        await { relay.pairing == null }
        assertEquals(ARRIVAL.videoId, local?.videoId, "given up, the Mac plays on")
        assertTrue(tv.played.isEmpty())
    }

    @Test
    fun `the first time the TV wants its code, the device that picked it is asked, until the code is right`() =
        runBlocking {
            discover()
            tv.paired = false
            relay.cast(BEDROOM.id, ARRIVAL, "phone")
            await { relay.shared().pairing != null }
            assertEquals(ConnectPairing(receiverId = BEDROOM.id, `for` = "phone", attempt = 1L), relay.shared().pairing)
            assertEquals(1, tv.codesShown)

            relay.pair(BEDROOM.id, "0000")
            await { relay.shared().pairing?.failed == true }
            assertEquals(2, tv.codesShown, "a wrong code: the TV shows a new one")
            assertEquals(2L, relay.shared().pairing?.attempt)
            assertTrue(tv.played.isEmpty())

            relay.pair(BEDROOM.id, tv.code)
            await { tv.played.isNotEmpty() }
            assertNull(relay.shared().pairing)
            assertTrue(tv.paired)
            assertEquals(BEDROOM.id, relay.shared().casting)
        }

    @Test
    fun `giving up the code connects to nothing`() = runBlocking {
        discover()
        tv.paired = false
        relay.cast(BEDROOM.id, ARRIVAL, "phone")
        await { relay.shared().pairing != null }
        relay.pair("someone-else", "1234")
        relay.pair(BEDROOM.id, null)
        await { relay.shared().pairing == null }
        delay(100)
        assertFalse(relay.active)
        assertTrue(tv.played.isEmpty())
        assertTrue(tv.pinsClosed > 0, "the pairing was let go")
    }

    @Test
    fun `a stop while the TV waits for its code gives the cast up, and leaves the Mac's player alone`() = runBlocking {
        discover()
        tv.paired = false
        val mac = RecordingReceiver()
        relay.cast(BEDROOM.id, ARRIVAL, "phone")
        await { relay.shared().pairing != null }
        relay.receiver(mac).stop()
        await { relay.shared().pairing == null }
        relay.pair(BEDROOM.id, tv.code)
        delay(100)
        assertFalse(relay.active)
        assertTrue(tv.played.isEmpty())
        assertTrue(mac.calls.isEmpty(), "the stop was for the cast")
    }

    @Test
    fun `while it casts, Connect's commands for the Mac go to the TV, and stop lets the TV go`() = runBlocking {
        discover()
        val mac = RecordingReceiver()
        val receiver = relay.receiver(mac)
        relay.cast(BEDROOM.id, ARRIVAL, "phone")
        await { tv.played.isNotEmpty() }
        receiver.pause()
        receiver.seek(42.0)
        receiver.resume()
        await { tv.commands.size == 3 }
        assertEquals(listOf("pause", "seek 42.0", "resume"), tv.commands.toList())
        assertTrue(mac.calls.isEmpty(), "the Mac's own player is left alone")

        receiver.play(ARRIVAL.copy(videoId = OTHER_VIDEO))
        receiver.pause()
        await { tv.played.size == 2 && tv.commands.size == 4 }
        assertTrue(tv.played.last().first.contains(OTHER_VIDEO), "a play for the Mac plays on the TV")
        assertEquals(OTHER_VIDEO, tv.pausedAfter, "a pause right after a play pauses what it plays")

        receiver.stop()
        await { !relay.active }
        await { reports.lastOrNull() == null && tv.commands.contains("stop") }
        receiver.pause()
        assertEquals(listOf("pause"), mac.calls, "with the TV let go, the Mac's player has them again")
    }

    @Test
    fun `with nothing sent, what the Mac plays goes over, and with nothing at all it waits for the next play`() =
        runBlocking {
            discover()
            local = ARRIVAL.copy(startPositionSeconds = 1234.0)
            relay.cast(BEDROOM.id, next = null, from = "phone")
            await { tv.played.isNotEmpty() }
            assertEquals(1234.0, tv.played.single().second)

            relay.stop()
            await { !relay.active }
            relay.cast(BEDROOM.id, next = null, from = "phone")
            await { relay.active }
            delay(100)
            assertEquals(1, tv.played.size, "connected, it plays nothing yet")
            relay.receiver(RecordingReceiver()).play(ARRIVAL)
            await { tv.played.size == 2 }
        }

    @Test
    fun `what ends on the TV ends for Connect too, its progress saved`() = runBlocking {
        discover()
        relay.cast(BEDROOM.id, ARRIVAL, "phone")
        tv.status = AirPlayStatus(10.0, 100.0, playing = true)
        await { reports.lastOrNull()?.positionSeconds == 10.0 }
        tv.status = AirPlayStatus(95.0, 100.0, playing = true)
        await { saved.any { it.second.positionSeconds == 95.0 } }
        tv.status = null
        await { reports.lastOrNull() == null && relay.playing == null }
        assertEquals(ARRIVAL.videoId, saved.last().first)
    }

    @Test
    fun `a video sent without a position starts where the profile left off`() = runBlocking {
        discover()
        resume[ARRIVAL.videoId] = 321.0
        relay.cast(BEDROOM.id, ARRIVAL, "phone")
        await { tv.played.isNotEmpty() }
        assertEquals(321.0, tv.played.single().second)
    }

    private suspend fun discover() {
        relay.refresh()
    }

    private suspend fun await(condition: () -> Boolean) {
        withTimeout(5.seconds) {
            while (!Snapshot.withMutableSnapshot { condition() }) delay(10)
        }
    }

    private class RecordingReceiver : ConnectReceiver {
        val calls = mutableListOf<String>()
        override fun play(request: PlaybackRequest) {
            calls += "play"
        }
        override fun pause() {
            calls += "pause"
        }
        override fun resume() {
            calls += "resume"
        }
        override fun seek(positionSeconds: Double) {
            calls += "seek"
        }
        override fun stop() {
            calls += "stop"
        }
    }

    /** A TV that wants its code until paired, and plays whatever URL it is sent. */
    private class FakeTv : AirPlayConnector {
        var found = listOf(BEDROOM)

        @Volatile var paired = true

        @Volatile var status: AirPlayStatus? = AirPlayStatus(0.0, 6960.0, playing = true)

        @Volatile var code = "4711"

        @Volatile var codesShown = 0

        @Volatile var pinsClosed = 0

        @Volatile var pausedAfter: String? = null
        val played = Collections.synchronizedList(mutableListOf<Pair<String, Double>>())
        val commands = Collections.synchronizedList(mutableListOf<String>())

        override suspend fun browse() = found

        override fun isThisMac(receiver: AirPlayReceiver) = receiver.host == THIS_MAC.host

        override suspend fun open(receiver: AirPlayReceiver): AirPlayLink {
            if (!paired) throw AirPlayPairingRequired("show your code")
            return object : AirPlayLink {
                override suspend fun play(url: String, startSeconds: Double) {
                    played += url to startSeconds
                }

                override suspend fun status() = status

                override suspend fun pause() {
                    pausedAfter = played.lastOrNull()?.first?.substringAfter("/stream/")?.substringBefore("/")
                    commands += "pause"
                }

                override suspend fun resume() {
                    commands += "resume"
                }

                override suspend fun seek(seconds: Double) {
                    commands += "seek $seconds"
                }

                override suspend fun stop() {
                    commands += "stop"
                }

                override fun close() = Unit
            }
        }

        override fun pin(receiver: AirPlayReceiver) = object : AirPlayPin {
            override suspend fun start() {
                codesShown++
            }

            override suspend fun finish(pin: String) {
                if (pin != code) throw AirPlayWrongPin("not $pin")
                paired = true
            }

            override fun close() {
                pinsClosed++
            }
        }
    }

    private companion object {
        const val OTHER_VIDEO = "0195a000-0000-7000-8000-000000000009"
        val BEDROOM = AirPlayReceiver(
            id = "02:00:00:10:86:56",
            name = "bedroom-tv",
            host = "192.168.6.236",
            port = 7000,
            features = 0x38BCF46_007F8AD0L,
            flags = 0x244,
            model = "Q60DD",
        )
        val SPEAKER = AirPlayReceiver(
            id = "D0:03:4B:5F:16:34",
            name = "Wohnzimmer",
            host = "192.168.6.245",
            port = 7000,
            features = 0x1C340_445D0A00L,
            flags = 0x4,
            model = "AirPort10,115",
        )
        val THIS_MAC = AirPlayReceiver(
            id = "26:C5:F9:B9:9F:6E",
            name = "this-mac",
            host = "192.168.6.25",
            port = 7000,
            features = 0x38174FDE_4A7FCFD5L,
            flags = 0x204,
            model = "Mac17,8",
        )
        val ARRIVAL = PlaybackRequest(
            titleId = "0195a000-0000-7000-8000-000000000001",
            videoId = "0195a000-0000-7000-8000-000000000002",
            title = "Arrival",
            episodeId = null,
            subtitle = null,
        )
    }
}
