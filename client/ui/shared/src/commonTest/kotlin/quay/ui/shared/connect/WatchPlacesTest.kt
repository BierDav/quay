package quay.ui.shared.connect

import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import quay.api.connect.ConnectEvent
import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectCastReceiver
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.ConnectPairing
import quay.api.generated.models.ConnectPlayback
import quay.api.generated.models.SendConnectCommandInputBody
import quay.ui.shared.PlaybackRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val T0 = Instant.parse("2026-12-24T20:00:00Z")
private const val VIDEO = "0195a000-0000-7000-8000-000000000002"
private val HOME_ALONE = PlaybackRequest("0195a000-0000-7000-8000-000000000001", null, VIDEO, "Home Alone", null)

private fun device(
    id: String,
    name: String,
    kind: ConnectDevice.Kind,
    canPlay: Boolean = true,
    receivers: List<ConnectCastReceiver>? = null,
) = ConnectDevice(
    active = false,
    canPlay = canPlay,
    connectedAt = T0,
    id = id,
    kind = kind,
    name = name,
    updatedAt = T0,
    receivers = receivers,
)

private fun airPlay(id: String, name: String) = ConnectCastReceiver(id, ConnectCastReceiver.Kind.AIRPLAY, name)

private val PHONE = device("phone", "Pixel", ConnectDevice.Kind.PHONE)
private val MAC =
    device("mac", "David's MacBook Pro", ConnectDevice.Kind.DESKTOP, receivers = listOf(airPlay("atv", "Wohnzimmer")))
private val BEDROOM = device("tv", "Bedroom TV", ConnectDevice.Kind.TV)

private fun playback(paused: Boolean = false, video: String = VIDEO) = ConnectPlayback(
    durationSeconds = 6180.0,
    paused = paused,
    positionSeconds = 1.0,
    title = "Home Alone",
    titleId = HOME_ALONE.titleId,
    videoId = video,
)

class WatchPlacesTest {
    private val server = FakeConnectServer()

    private fun List<WatchPlace>.ids(text: String) = called(text).map { it.id }

    @Test
    fun `the other devices are offered, and the TVs they cast to`() {
        val places = watchPlaces("phone", listOf(PHONE, MAC, BEDROOM))

        assertEquals(listOf("mac", "tv", "atv"), places.map { it.id })
        val appleTv = places.last()
        assertEquals("Wohnzimmer", appleTv.name)
        assertEquals(WatchPlaceKind.AIRPLAY, appleTv.kind)
        assertEquals("David's MacBook Pro", appleTv.through)
        assertTrue(places.all { it.reachable })
    }

    @Test
    fun `a device is found by ID, name, part of its name or what it is`() {
        val places = watchPlaces("phone", listOf(PHONE, MAC, BEDROOM))

        assertEquals(listOf("tv"), places.ids("tv"), "an ID goes first")
        assertEquals(listOf("tv"), places.ids("bedroom tv"))
        assertEquals(listOf("tv"), places.ids("the bedroom"))
        assertEquals(listOf("atv"), places.ids("Apple TV"))
        assertEquals(listOf("atv"), places.ids("auf dem Fernseher im Wohnzimmer"))
        assertEquals(listOf("mac"), places.ids("davids macbook"))
        assertEquals(listOf("mac"), places.ids("my computer"))
        assertEquals(setOf("tv", "atv"), places.ids("my television").toSet(), "both are televisions")
        assertEquals(emptyList(), places.ids("kitchen"))
        assertEquals(emptyList(), places.ids("the"))
    }

    @Test
    fun `of several televisions the one that can be reached is meant`() {
        val off = BEDROOM.copy(canPlay = false)
        assertEquals(listOf("atv"), watchPlaces("phone", listOf(PHONE, MAC, off)).ids("the television"))
        // Named, it is meant all the same, for the caller to hear that it can't be reached.
        assertEquals(listOf("tv"), watchPlaces("phone", listOf(PHONE, MAC, off)).ids("Bedroom TV"))
    }

    @Test
    fun `this phone is meant by its name and by pointing at it`() {
        for (words in listOf("this phone", "Pixel", "my phone", "here", "das Handy")) {
            assertTrue(meansThisDevice(words, "Pixel"), words)
        }
        for (words in listOf("Bedroom TV", "the", "")) assertFalse(meansThisDevice(words, "Pixel"), words)
    }

    @Test
    fun `a device seen before is known while it is offline, once`() {
        val known = KnownWatchPlaces().seen(watchPlaces("phone", listOf(PHONE, MAC, BEDROOM)), T0)

        val places = known.with(watchPlaces("phone", listOf(PHONE, BEDROOM)))
        assertEquals(listOf("tv", "mac", "atv"), places.map { it.id })
        assertFalse(places.last().reachable)
        assertEquals("David's MacBook Pro", places.last().through)

        assertEquals(known, KnownWatchPlaces.decode(known.encode()))
        assertEquals(KnownWatchPlaces(), KnownWatchPlaces.decode("{"))
        val sameEvening = known.seen(watchPlaces("phone", listOf(PHONE, MAC, BEDROOM)), T0 + 9.seconds)
        assertEquals(known, sameEvening, "seeing them again is nothing new")

        // Installed again it has a new ID, and is the same television to its owner.
        val again = known.seen(watchPlaces("phone", listOf(BEDROOM.copy(id = "tv-2"))), T0 + 1.days)
        assertEquals(listOf("tv-2", "mac", "atv"), again.places.map { it.id })
        assertEquals(
            listOf("tv-2"),
            again.seen(watchPlaces("phone", listOf(BEDROOM.copy(id = "tv-2"))), T0 + 91.days)
                .places.map { it.id },
            "what hasn't been seen for long is forgotten",
        )
    }

    private fun TestScope.connect(vararg devices: ConnectDevice): QuayConnect {
        val identity = ConnectIdentity("phone", "Pixel", ConnectDevice.Kind.PHONE)
        val connect = QuayConnect(identity, server, backgroundScope)
        connect.start()
        server.events.trySend(ConnectEvent.Online)
        list(*devices)
        return connect
    }

    private fun TestScope.list(vararg devices: ConnectDevice) {
        server.events.trySend(ConnectEvent.Devices(devices.toList()))
        runCurrent()
    }

    private fun place(connect: QuayConnect, id: String) =
        watchPlaces("phone", connect.devices.value).first { it.id == id }

    @Test
    fun `playing on a television counts once it says so`() = runTest {
        val connect = connect(PHONE, BEDROOM)
        val tv = place(connect, "tv")

        connect.playOn(tv.device!!, null, HOME_ALONE)
        val (target, command) = server.sent.single()
        assertEquals("tv", target)
        assertEquals(SendConnectCommandInputBody.Action.PLAY, command.action)
        assertEquals(null, command.positionSeconds, "the television goes on where the profile left off")
        assertEquals("tv", connect.remembered.value)

        val start = async { connect.awaitStart(tv, VIDEO, 15.seconds) }
        list(PHONE, BEDROOM.copy(playback = playback(video = "another"), updatedAt = T0 + 1.seconds))
        list(PHONE, BEDROOM.copy(playback = playback(paused = true), updatedAt = T0 + 2.seconds))
        assertFalse(start.isCompleted, "it still loads")
        list(PHONE, BEDROOM.copy(playback = playback(), updatedAt = T0 + 3.seconds))
        assertEquals(RemoteStart.PLAYING, start.await())
    }

    @Test
    fun `a television that says nothing was only asked, and one that leaves is gone`() = runTest {
        val connect = connect(PHONE, BEDROOM)
        val tv = place(connect, "tv")

        val silent = async { connect.awaitStart(tv, VIDEO, 15.seconds) }
        advanceTimeBy(16.seconds)
        assertEquals(RemoteStart.ASKED, silent.await())

        val leaving = async { connect.awaitStart(tv, VIDEO, 15.seconds) }
        list(PHONE)
        assertEquals(RemoteStart.GONE, leaving.await())
    }

    @Test
    fun `an Apple TV plays through the Mac, and may want its code first`() = runTest {
        val connect = connect(PHONE, MAC)
        val appleTv = place(connect, "atv")

        connect.playOn(appleTv.device!!, appleTv.receiverId, HOME_ALONE)
        val (target, command) = server.sent.single()
        assertEquals("mac", target)
        assertEquals(SendConnectCommandInputBody.Action.CAST, command.action)
        assertEquals("atv", command.receiverId)
        assertEquals(VIDEO, command.media?.videoId)

        val code = async { connect.awaitStart(appleTv, VIDEO, 15.seconds) }
        list(PHONE, MAC.copy(pairing = ConnectPairing(receiverId = "atv", `for` = "someone-else", attempt = 1)))
        assertFalse(code.isCompleted, "someone else is asked for it")
        list(PHONE, MAC.copy(pairing = ConnectPairing(receiverId = "atv", `for` = "phone", attempt = 1)))
        assertEquals(RemoteStart.CODE_NEEDED, code.await())

        val paired = async { connect.awaitStart(appleTv, VIDEO, 15.seconds) }
        val plays = MAC.copy(playback = playback(), updatedAt = T0 + 9.seconds)
        list(PHONE, plays)
        assertFalse(paired.isCompleted, "the Mac itself plays")
        list(PHONE, plays.copy(casting = "atv"))
        assertEquals(RemoteStart.PLAYING, paired.await())
        assertEquals("Wohnzimmer", plays.copy(casting = "atv").shownOn())
    }

    @Test
    fun `a device that can't be sent the video fails, and nothing plays here instead`() = runTest {
        val connect = connect(PHONE, BEDROOM)
        server.refuseSends = true

        assertFailsWith<ConnectException> {
            connect.playOn(place(connect, "tv").device!!, null, HOME_ALONE)
        }
        assertEquals(null, connect.remembered.value)
    }

    @Test
    fun `what plays elsewhere moves by transfer to a device, and by a cast to a television`() = runTest {
        // Paused, so that its position stands still.
        val playing = BEDROOM.copy(active = true, playback = playback(paused = true))
        val connect = connect(playing, PHONE, MAC)
        val now = connect.nowPlaying()!!

        connect.move(now, place(connect, "mac").device!!, null)
        assertEquals("tv" to "mac", server.transfers.single())

        connect.move(now, place(connect, "atv").device!!, "atv")
        val (target, command) = server.sent.single()
        assertEquals("mac", target)
        assertEquals("atv", command.receiverId)
        assertEquals(VIDEO, command.media?.videoId)
        assertEquals(1.0, command.positionSeconds)
    }
}
