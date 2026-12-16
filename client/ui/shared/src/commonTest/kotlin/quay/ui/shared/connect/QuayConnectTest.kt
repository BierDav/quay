package quay.ui.shared.connect

import androidx.compose.runtime.Composable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import quay.api.connect.ConnectEvent
import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectCastReceiver
import quay.api.generated.models.ConnectCommand
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.ConnectMedia
import quay.api.generated.models.ConnectPlayback
import quay.api.generated.models.ReportReceiversInputBody
import quay.api.generated.models.SendConnectCommandInputBody
import quay.ui.shared.PlaybackRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

internal class FakeConnectServer : ConnectServer {
    val events = Channel<ConnectEvent>(Channel.UNLIMITED)
    val sent = mutableListOf<Pair<String, SendConnectCommandInputBody>>()
    val reports = mutableListOf<ConnectPlayback?>()
    val activated = mutableListOf<String>()
    val transfers = mutableListOf<Pair<String, String>>()
    var refuseSends = false
    val identities = mutableListOf<ConnectIdentity>()

    /** While set, reports wait for it: they are on their way. */
    var reportGate: CompletableDeferred<Unit>? = null

    override suspend fun stream(identity: ConnectIdentity, onEvent: suspend (ConnectEvent) -> Unit) {
        identities += identity
        for (event in events) onEvent(event)
    }

    override suspend fun report(deviceId: String, playback: ConnectPlayback?) {
        reportGate?.await()
        reports += playback
    }

    override suspend fun send(target: String, command: SendConnectCommandInputBody) {
        if (refuseSends) throw ConnectException("gone")
        sent += target to command
    }

    override suspend fun activate(deviceId: String) {
        activated += deviceId
    }

    override suspend fun transfer(from: String, to: String) {
        transfers += from to to
    }

    val receivers = mutableListOf<Pair<String, ReportReceiversInputBody>>()

    override suspend fun receivers(deviceId: String, body: ReportReceiversInputBody) {
        receivers += deviceId to body
    }
}

private class RecordingReceiver : ConnectReceiver {
    val calls = mutableListOf<String>()
    override fun play(request: PlaybackRequest) {
        calls += "play ${request.videoId} at ${request.startPositionSeconds}"
    }
    override fun pause() {
        calls += "pause"
    }
    override fun resume() {
        calls += "resume"
    }
    override fun seek(positionSeconds: Double) {
        calls += "seek $positionSeconds"
    }
    override fun stop() {
        calls += "stop"
    }
}

/** Connects to any receiver while [able], noting each in [calls]. */
private class Caster(private val calls: MutableList<String>) : ConnectCastTargets {
    var able = true

    @Composable
    override fun targets(): List<CastTarget> = emptyList()

    override fun pick(target: CastTarget) = Unit

    @Composable
    override fun casting() = false

    override fun castTo(receiverId: String, playsNext: Boolean): Boolean {
        calls += "cast to $receiverId" + if (playsNext) ", then play" else ""
        return able
    }
}

private val T0 = Instant.parse("2026-12-15T20:00:00Z")
private const val TITLE = "0195a000-0000-7000-8000-000000000001"
private const val VIDEO = "0195a000-0000-7000-8000-000000000002"

private fun playback(position: Double, paused: Boolean = false) = ConnectPlayback(
    durationSeconds = 6960.0,
    paused = paused,
    positionSeconds = position,
    title = "Arrival",
    titleId = TITLE,
    videoId = VIDEO,
)

private fun device(
    id: String,
    kind: ConnectDevice.Kind = ConnectDevice.Kind.DESKTOP,
    active: Boolean = false,
    playback: ConnectPlayback? = null,
    updatedAt: Instant = T0,
) = ConnectDevice(
    active = active,
    canPlay = true,
    connectedAt = T0,
    id = id,
    kind = kind,
    name = id,
    updatedAt = updatedAt,
    playback = playback,
)

private val REQUEST = PlaybackRequest(TITLE, null, VIDEO, "Arrival", null)

class QuayConnectTest {
    private val time = TestTimeSource()
    private val server = FakeConnectServer()

    private fun TestScope.connect(
        alwaysPlayHere: Boolean = false,
        store: ConnectDeviceStore = InMemoryConnectDeviceStore(),
    ): QuayConnect {
        val connect = QuayConnect(
            ConnectIdentity("phone", "Phone", ConnectDevice.Kind.PHONE),
            server,
            backgroundScope,
            time,
            alwaysPlayHere,
            store,
        )
        connect.start()
        server.events.trySend(ConnectEvent.Online)
        runCurrent()
        return connect
    }

    @Test
    fun `play goes to the device that plays elsewhere, like Spotify`() = runTest {
        val connect = connect()
        server.events.trySend(
            ConnectEvent.Devices(listOf(device("laptop", active = true, playback = playback(600.0)), device("phone"))),
        )
        runCurrent()
        val playedHere = mutableListOf<PlaybackRequest>()

        connect.play(REQUEST) { playedHere += it }
        runCurrent()

        assertTrue(playedHere.isEmpty(), "Continue watching on the phone switches what the laptop plays")
        val (target, command) = server.sent.single()
        assertEquals("laptop", target)
        assertEquals(SendConnectCommandInputBody.Action.PLAY, command.action)
        assertEquals(VIDEO, command.media?.videoId)
        assertEquals("phone", command.from)
    }

    @Test
    fun `with nothing remembered, play stays here unless another device plays, and here when sending fails`() =
        runTest {
            val connect = connect()
            val playedHere = mutableListOf<PlaybackRequest>()

            connect.play(REQUEST) { playedHere += it }
            server.events.trySend(ConnectEvent.Devices(listOf(device("phone", active = true), device("laptop"))))
            runCurrent()
            connect.play(REQUEST) { playedHere += it }

            // Active but idle, and never picked: the bar offers this device, so nothing goes there.
            server.events.trySend(ConnectEvent.Devices(listOf(device("laptop", active = true), device("phone"))))
            runCurrent()
            connect.play(REQUEST) { playedHere += it }
            runCurrent()
            assertTrue(server.sent.isEmpty(), "sent ${server.sent}")

            server.events.trySend(
                ConnectEvent.Devices(
                    listOf(device("laptop", active = true, playback = playback(1.0)), device("phone")),
                ),
            )
            runCurrent()
            server.refuseSends = true
            connect.play(REQUEST) { playedHere += it }
            runCurrent()

            assertEquals(4, playedHere.size)
            assertEquals("gone", connect.error.value)
        }

    @Test
    fun `a play while the bar shows another device goes there, and here once that device dropped out`() = runTest {
        val connect = connect()
        val tv = device("tv", ConnectDevice.Kind.TV, active = true, playback = playback(600.0))
        server.events.trySend(ConnectEvent.Devices(listOf(tv, device("phone"))))
        runCurrent()
        val playedHere = mutableListOf<PlaybackRequest>()

        connect.play(REQUEST) { playedHere += it }
        runCurrent()
        assertEquals("tv", server.sent.single().first)
        assertTrue(playedHere.isEmpty())

        // Still listed but unable to play (a TV whose player Android won't open), then gone from the list.
        server.events.trySend(ConnectEvent.Devices(listOf(tv.copy(canPlay = false), device("phone"))))
        runCurrent()
        connect.play(REQUEST) { playedHere += it }
        server.events.trySend(ConnectEvent.Devices(listOf(device("phone"))))
        runCurrent()
        connect.play(REQUEST) { playedHere += it }
        runCurrent()

        assertEquals(2, playedHere.size)
        assertEquals(1, server.sent.size, "nothing more went to the TV")
    }

    @Test
    fun `a device picked while nothing plays is only selected, and survives a restart as where plays go`() = runTest {
        val store = InMemoryConnectDeviceStore()
        val devices = listOf(device("tv", ConnectDevice.Kind.TV), device("laptop", active = true), device("phone"))
        val first = connect(store = store)
        server.events.trySend(ConnectEvent.Devices(devices))
        runCurrent()
        assertEquals("phone", first.selected()?.id, "nothing picked yet: this device")

        first.pick(devices[0])
        runCurrent()
        assertEquals("tv", first.selected()?.id)
        assertTrue(server.sent.isEmpty() && server.activated.isEmpty(), "nothing plays, so nothing is sent")
        first.stop()

        // The app starts again: a new Connect over the same store.
        val second = connect(store = store)
        server.events.trySend(ConnectEvent.Devices(devices))
        runCurrent()
        assertEquals("tv", second.remembered.value)
        assertEquals("tv", second.selected()?.id)
        val playedHere = mutableListOf<PlaybackRequest>()
        second.play(REQUEST) { playedHere += it }
        runCurrent()
        assertTrue(playedHere.isEmpty())
        assertEquals("tv", server.sent.single().first)
        assertEquals(SendConnectCommandInputBody.Action.PLAY, server.sent.single().second.action)
    }

    @Test
    fun `while the remembered device is away this one stands in, and it is selected again once back`() = runTest {
        val connect = connect(store = InMemoryConnectDeviceStore("tv"))
        val playedHere = mutableListOf<PlaybackRequest>()
        // The TV is offline, then listed but unable to play: this device shows and plays.
        for (listed in listOf(emptyList(), listOf(device("tv", ConnectDevice.Kind.TV).copy(canPlay = false)))) {
            server.events.trySend(ConnectEvent.Devices(listed + device("phone")))
            runCurrent()
            assertEquals("phone", connect.selected()?.id)
            connect.play(REQUEST) { playedHere += it }
            runCurrent()
        }
        assertEquals(2, playedHere.size)
        assertTrue(server.sent.isEmpty())
        assertEquals("tv", connect.remembered.value, "playing here as a stand-in forgets nothing")

        server.events.trySend(ConnectEvent.Devices(listOf(device("tv", ConnectDevice.Kind.TV), device("phone"))))
        runCurrent()
        assertEquals("tv", connect.selected()?.id)
        connect.play(REQUEST) { playedHere += it }
        runCurrent()
        assertEquals("tv", server.sent.single().first)
    }

    @Test
    fun `playing on another device or picking one while something plays remembers it`() = runTest {
        val store = InMemoryConnectDeviceStore()
        val connect = connect(store = store)
        val tv = device("tv", ConnectDevice.Kind.TV, active = true, playback = playback(600.0))
        server.events.trySend(ConnectEvent.Devices(listOf(tv, device("laptop"), device("phone"))))
        runCurrent()
        connect.play(REQUEST) {}
        runCurrent()
        assertEquals("tv", store.load())

        connect.pick(device("laptop"))
        runCurrent()
        assertEquals(listOf("laptop"), server.activated, "what plays moves there")
        assertEquals("laptop", store.load())
    }

    @Test
    fun `a TV always plays what is started on it`() = runTest {
        val connect = connect(alwaysPlayHere = true)
        server.events.trySend(ConnectEvent.Devices(listOf(device("laptop", active = true), device("phone"))))
        runCurrent()
        var playedHere = false
        connect.play(REQUEST) { playedHere = true }
        assertTrue(playedHere)
        assertTrue(server.sent.isEmpty())
    }

    @Test
    fun `commands for this device reach the receiver`() = runTest {
        val connect = connect()
        val receiver = RecordingReceiver()
        connect.receiver = receiver
        val media = ConnectMedia(titleId = TITLE, videoId = VIDEO, title = "Arrival")
        listOf(
            ConnectCommand(ConnectCommand.Action.PLAY, "1", media = media, positionSeconds = 605.0),
            ConnectCommand(ConnectCommand.Action.PAUSE, "2"),
            ConnectCommand(ConnectCommand.Action.SEEK, "3", positionSeconds = 1200.0),
            ConnectCommand(ConnectCommand.Action.RESUME, "4"),
            ConnectCommand(ConnectCommand.Action.STOP, "5"),
        ).forEach { server.events.trySend(ConnectEvent.Command(it)) }
        runCurrent()
        assertEquals(listOf("play $VIDEO at 605.0", "pause", "seek 1200.0", "resume", "stop"), receiver.calls)
    }

    @Test
    fun `the mini player follows the active remote device and advances its position`() = runTest {
        val connect = connect()
        assertNull(connect.nowPlaying())

        server.events.trySend(
            ConnectEvent.Devices(listOf(device("tv", ConnectDevice.Kind.TV, true, playback(600.0)), device("phone"))),
        )
        runCurrent()
        assertEquals("tv", connect.nowPlaying()?.device?.id)
        assertEquals(600.0, connect.nowPlaying()?.positionSeconds)

        time += 10.seconds
        assertEquals(610.0, connect.nowPlaying()?.positionSeconds)

        // Another device's report does not restart the TV's clock.
        server.events.trySend(
            ConnectEvent.Devices(
                listOf(
                    device("tv", ConnectDevice.Kind.TV, true, playback(600.0)),
                    device(
                        "phone",
                        updatedAt =
                        T0 + 9.seconds,
                    ),
                ),
            ),
        )
        runCurrent()
        assertEquals(610.0, connect.nowPlaying()?.positionSeconds)

        // This device playing is not the mini player's business.
        server.events.trySend(
            ConnectEvent.Devices(listOf(device("phone", active = true, playback = playback(1.0)), device("tv"))),
        )
        runCurrent()
        assertNull(connect.nowPlaying())
    }

    @Test
    fun `pause and seek show at once and send the command`() = runTest {
        val connect = connect()
        val tv = device("tv", ConnectDevice.Kind.TV, true, playback(600.0))
        server.events.trySend(ConnectEvent.Devices(listOf(tv, device("phone"))))
        runCurrent()

        connect.pause(tv)
        runCurrent()
        assertEquals(true, connect.nowPlaying()?.paused)
        time += 3.seconds
        assertEquals(600.0, connect.nowPlaying()?.positionSeconds, "paused, it stays put")

        connect.seek(tv, 1200.0)
        runCurrent()
        assertEquals(1200.0, connect.nowPlaying()?.positionSeconds)
        assertEquals(
            listOf(SendConnectCommandInputBody.Action.PAUSE, SendConnectCommandInputBody.Action.SEEK),
            server.sent.map { it.second.action },
        )

        // The TV's own report replaces the guess.
        server.events.trySend(
            ConnectEvent.Devices(
                listOf(
                    device("tv", ConnectDevice.Kind.TV, true, playback(1201.0, paused = true), T0 + 4.seconds),
                    device("phone"),
                ),
            ),
        )
        runCurrent()
        assertEquals(1201.0, connect.nowPlaying()?.positionSeconds)
    }

    @Test
    fun `a device that can't play right now reconnects to say so, and again when it can`() = runTest {
        val connect = connect()
        connect.canPlay(false)
        runCurrent()
        connect.canPlay(false)
        connect.canPlay(true)
        runCurrent()
        assertEquals(listOf(true, false, true), server.identities.map { it.canPlay })
        assertEquals("phone", server.identities.last().id)
    }

    @Test
    fun `a command the device never answers gives way after a few seconds, and at once for another video`() = runTest {
        val connect = connect()
        val tv = device("tv", ConnectDevice.Kind.TV, true, playback(600.0, paused = true))
        server.events.trySend(ConnectEvent.Devices(listOf(tv, device("phone"))))
        runCurrent()

        connect.seek(tv, 2400.0)
        runCurrent()
        assertEquals(2400.0, connect.nowPlaying()?.positionSeconds)
        // The TV never reports again: past the hold its own state shows, and the timer drops the guess.
        time += 6.seconds
        assertEquals(600.0, connect.nowPlaying()?.positionSeconds)
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(connect.optimistic.value.isEmpty())

        // The TV moves on to another video: the guess for the old one goes at once.
        connect.seek(tv, 1800.0)
        runCurrent()
        val next = playback(12.0, paused = true).copy(videoId = "0195a000-0000-7000-8000-000000000003")
        server.events.trySend(
            ConnectEvent.Devices(
                listOf(device("tv", ConnectDevice.Kind.TV, true, next, T0 + 7.seconds), device("phone")),
            ),
        )
        runCurrent()
        assertEquals(12.0, connect.nowPlaying()?.positionSeconds)
        assertTrue(connect.optimistic.value.isEmpty())
    }

    @Test
    fun `a seek shows until the device reports near it, or for a few seconds at most`() = runTest {
        val connect = connect()
        val tv = device("tv", ConnectDevice.Kind.TV, true, playback(600.0, paused = true))
        server.events.trySend(ConnectEvent.Devices(listOf(tv, device("phone"))))
        runCurrent()
        fun report(position: Double, at: Int) {
            server.events.trySend(
                ConnectEvent.Devices(
                    listOf(
                        device("tv", ConnectDevice.Kind.TV, true, playback(position, paused = true), T0 + at.seconds),
                        device("phone"),
                    ),
                ),
            )
            runCurrent()
        }

        connect.seek(tv, 2400.0)
        runCurrent()
        // A report sent before the seek reached the TV still shows the old place: the bar keeps the target.
        time += 1.seconds
        report(600.0, at = 1)
        assertEquals(2400.0, connect.nowPlaying()?.positionSeconds)
        // The TV reports near the target: its own word wins.
        report(2399.0, at = 2)
        assertEquals(2399.0, connect.nowPlaying()?.positionSeconds)

        // A seek the TV never takes up gives way to its reports after the hold.
        connect.seek(tv, 3600.0)
        runCurrent()
        time += 2.seconds
        report(2399.0, at = 4)
        assertEquals(3600.0, connect.nowPlaying()?.positionSeconds)
        time += 5.seconds // QuayConnect's hold
        report(2399.0, at = 10)
        assertEquals(2399.0, connect.nowPlaying()?.positionSeconds)
    }

    @Test
    fun `reports go out on changes and every few seconds, not on every frame`() = runTest {
        val connect = connect()
        connect.report(playback(10.0))
        runCurrent()
        connect.report(playback(10.5))
        runCurrent()
        time += 1.seconds
        connect.report(playback(11.0))
        runCurrent()
        assertEquals(1, server.reports.size, "position ticks inside the interval are skipped")

        connect.report(playback(11.0, paused = true))
        runCurrent()
        connect.report(playback(300.0, paused = true))
        runCurrent()
        connect.report(null)
        runCurrent()
        assertEquals(listOf(10.0, 11.0, 300.0, null), server.reports.map { it?.positionSeconds })

        // Reconnecting tells the server again.
        connect.report(playback(42.0))
        runCurrent()
        val before = server.reports.size
        server.events.trySend(ConnectEvent.Online)
        runCurrent()
        assertEquals(before + 1, server.reports.size)
    }

    @Test
    fun `a report still on its way over the old stream does not stop the replay over the new one`() = runTest {
        val connect = connect()
        val gate = CompletableDeferred<Unit>()
        server.reportGate = gate
        connect.report(playback(42.0))
        runCurrent()

        // The stream drops and comes back while the report is on its way; then it arrives, at the old server
        // session.
        server.events.trySend(ConnectEvent.Online)
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(listOf(42.0, 42.0), server.reports.map { it?.positionSeconds }, "the new session hears it too")
    }

    @Test
    fun `a device picked while another plays shows that playback until it reports its own`() = runTest {
        val connect = connect()
        val tv = device("tv", ConnectDevice.Kind.TV, active = true, playback = playback(600.0))
        server.events.trySend(ConnectEvent.Devices(listOf(tv, device("laptop"), device("phone"))))
        runCurrent()
        time += 10.seconds
        connect.activate(device("laptop"))
        runCurrent()
        // The server moved playback: the laptop is active but its player has not started, and the TV stopped.
        val moved = listOf(device("laptop", active = true), device("tv", ConnectDevice.Kind.TV), device("phone"))
        server.events.trySend(ConnectEvent.Devices(moved))
        runCurrent()
        assertEquals("laptop", connect.nowPlaying()?.device?.id, "the bar stays, on the laptop")
        assertEquals(610.0, connect.nowPlaying()?.positionSeconds)
        assertEquals("laptop", connect.selected()?.id)
        time += 5.seconds
        assertEquals(615.0, connect.nowPlaying()?.positionSeconds)

        // Its own report wins, and once it stops the handoff is long gone.
        val started = device("laptop", active = true, playback = playback(612.0), updatedAt = T0 + 15.seconds)
        server.events.trySend(ConnectEvent.Devices(listOf(started, device("tv"), device("phone"))))
        runCurrent()
        assertEquals(612.0, connect.nowPlaying()?.positionSeconds)
        server.events.trySend(ConnectEvent.Devices(moved))
        runCurrent()
        assertNull(connect.nowPlaying())
    }

    @Test
    fun `playback moved from this device shows on the new one until it reports`() = runTest {
        val connect = connect()
        server.events.trySend(ConnectEvent.Devices(listOf(device("tv", ConnectDevice.Kind.TV), device("phone"))))
        runCurrent()
        connect.report(playback(300.0))
        runCurrent()
        connect.pick(device("tv", ConnectDevice.Kind.TV))
        runCurrent()
        // The TV is active but its player has not started yet.
        server.events.trySend(
            ConnectEvent.Devices(listOf(device("tv", ConnectDevice.Kind.TV, active = true), device("phone"))),
        )
        runCurrent()
        assertEquals("tv", connect.nowPlaying()?.device?.id, "the bar stays, on the TV")
        assertEquals(300.0, connect.nowPlaying()?.positionSeconds)
    }

    @Test
    fun `a handoff the device never starts, or one to this device, lets the bar go`() = runTest {
        val connect = connect()
        val tv = device("tv", ConnectDevice.Kind.TV, active = true, playback = playback(600.0))
        server.events.trySend(ConnectEvent.Devices(listOf(tv, device("laptop"), device("phone"))))
        runCurrent()
        connect.activate(device("laptop"))
        server.events.trySend(
            ConnectEvent.Devices(listOf(device("laptop", active = true), device("tv"), device("phone"))),
        )
        runCurrent()
        time += 16.seconds
        assertNull(connect.nowPlaying(), "it never started")

        server.events.trySend(ConnectEvent.Devices(listOf(tv, device("laptop"), device("phone"))))
        runCurrent()
        connect.activate(device("phone"))
        server.events.trySend(
            ConnectEvent.Devices(listOf(device("phone", active = true), device("tv"), device("laptop"))),
        )
        runCurrent()
        assertNull(connect.nowPlaying(), "this device's own player takes over")
    }

    @Test
    fun `a cast command connects to the receiver first, then plays what it brings`() = runTest {
        val connect = connect()
        val receiver = RecordingReceiver()
        connect.receiver = receiver
        val cast = Caster(receiver.calls)
        connect.cast = cast
        val media = ConnectMedia(titleId = TITLE, videoId = VIDEO, title = "Arrival")
        listOf(
            ConnectCommand(ConnectCommand.Action.CAST, "1", receiverId = "airplay"),
            ConnectCommand(ConnectCommand.Action.CAST, "2", receiverId = "tv", media = media, positionSeconds = 30.0),
        ).forEach { server.events.trySend(ConnectEvent.Command(it)) }
        runCurrent()
        assertEquals(listOf("cast to airplay", "cast to tv, then play", "play $VIDEO at 30.0"), receiver.calls)

        // Where it cannot connect, nothing plays here instead.
        receiver.calls.clear()
        cast.able = false
        server.events.trySend(
            ConnectEvent.Command(ConnectCommand(ConnectCommand.Action.CAST, "3", receiverId = "tv", media = media)),
        )
        runCurrent()
        connect.cast = null
        server.events.trySend(
            ConnectEvent.Command(ConnectCommand(ConnectCommand.Action.CAST, "4", receiverId = "tv", media = media)),
        )
        runCurrent()
        assertEquals(listOf("cast to tv, then play"), receiver.calls)
    }

    @Test
    fun `casting through another device moves what plays there and makes it the one to watch on`() = runTest {
        val connect = connect()
        val tv = device("tv", ConnectDevice.Kind.TV, active = true, playback = playback(600.0, paused = true))
        server.events.trySend(ConnectEvent.Devices(listOf(tv, device("mac"), device("phone"))))
        runCurrent()
        connect.castVia(device("mac"), "airplay")
        runCurrent()
        val (target, cast) = server.sent.single()
        assertEquals("mac", target)
        assertEquals(SendConnectCommandInputBody.Action.CAST, cast.action)
        assertEquals("airplay", cast.receiverId)
        assertEquals(VIDEO, cast.media?.videoId)
        assertEquals(600.0, cast.positionSeconds)
        assertEquals("phone", cast.from)
        assertEquals("mac", connect.remembered.value)
    }

    @Test
    fun `casting through the device that plays only routes it there, without sending the video again`() = runTest {
        val connect = connect()
        val mac = device("mac", active = true, playback = playback(600.0, paused = false))
        server.events.trySend(ConnectEvent.Devices(listOf(mac, device("phone"))))
        runCurrent()
        connect.castVia(mac, "airplay")
        runCurrent()
        val cast = server.sent.single().second
        assertEquals("airplay", cast.receiverId)
        assertNull(cast.media)
        assertNull(cast.positionSeconds)
    }

    @Test
    fun `casting through another device while nothing plays only connects it`() = runTest {
        val connect = connect()
        server.events.trySend(ConnectEvent.Devices(listOf(device("mac"), device("phone"))))
        runCurrent()
        connect.castVia(device("mac"), "airplay")
        runCurrent()
        val cast = server.sent.single().second
        assertEquals("airplay", cast.receiverId)
        assertNull(cast.media)
        assertNull(cast.positionSeconds)
        assertEquals("mac", connect.selected()?.id)
    }

    @Test
    fun `the receivers this device reaches go out when they change, and again on a new stream`() = runTest {
        val connect = connect()
        val tv = ConnectCastReceiver(id = "tv", kind = ConnectCastReceiver.Kind.CHROMECAST, name = "TV")
        connect.shareReceivers(SharedReceivers(listOf(tv)))
        connect.shareReceivers(SharedReceivers(listOf(tv)))
        runCurrent()
        assertEquals(listOf("phone" to ReportReceiversInputBody(listOf(tv))), server.receivers)
        connect.shareReceivers(SharedReceivers(listOf(tv), casting = "tv"))
        runCurrent()
        assertEquals("tv", server.receivers.last().second.casting)
        server.events.trySend(ConnectEvent.Online)
        runCurrent()
        assertEquals(3, server.receivers.size, "told again over the new stream")
        assertEquals(server.receivers[1], server.receivers[2])
    }

    @Test
    fun `picking a device activates it and moving playback transfers it`() = runTest {
        val connect = connect()
        connect.activate(device("tv"))
        connect.transfer(device("tv"), device("laptop"))
        runCurrent()
        assertEquals(listOf("tv"), server.activated)
        assertEquals(listOf("tv" to "laptop"), server.transfers)
    }
}
