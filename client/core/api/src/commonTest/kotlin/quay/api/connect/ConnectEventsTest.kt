package quay.api.connect

import io.ktor.websocket.Frame
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import quay.api.generated.models.ConnectCommand
import quay.api.generated.models.ConnectDevice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectEventsTest {
    @Test
    fun readsDevicesAndCommandsFromTheSocket() = runTest {
        val frames = Channel<Frame>(Channel.UNLIMITED)
        STREAM.forEach { frames.send(Frame.Text(it)) }
        frames.close()
        val events = mutableListOf<ConnectEvent>()
        readConnectEvents(frames) { events += it }

        assertEquals(3, events.size, "hello, devices, command; the unknown event and the bad one are skipped")
        assertIs<ConnectEvent.Online>(events[0])
        val devices = assertIs<ConnectEvent.Devices>(events[1]).devices
        assertEquals(listOf("tv", "mac-1"), devices.map { it.id })
        assertEquals("Arrival", devices[0].playback?.title)
        assertEquals(true, devices[0].active)
        val command = assertIs<ConnectEvent.Command>(events[2]).command
        assertEquals(ConnectCommand.Action.SEEK, command.action)
        assertEquals(1200.0, command.positionSeconds)
    }

    @Test
    fun `a stream that goes silent ends, so the app reconnects`() = runTest {
        val frames = Channel<Frame>(Channel.UNLIMITED)
        val events = mutableListOf<ConnectEvent>()
        val stream = async { runCatching { readConnectEvents(frames) { events += it } } }
        frames.send(Frame.Text("""{"event":"hello"}"""))
        repeat(4) {
            delay(STREAM_SILENCE - 30.seconds)
            frames.send(Frame.Text("""{"event":"ping"}"""))
        }
        runCurrent()
        assertTrue(stream.isActive, "the stream ended while heartbeats arrived")
        // ...and silence ends it.
        delay(STREAM_SILENCE + 1.seconds)
        assertIs<ConnectStreamStalledException>(stream.await().exceptionOrNull())
        assertEquals(listOf<ConnectEvent>(ConnectEvent.Online), events)
    }

    private companion object {
        val STREAM = listOf(
            """{"event":"hello","data":{"deviceId":"mac-1"}}""",
            """
            {
              "event": "devices",
              "data": {
                "devices": [
                  {
                    "id": "tv",
                    "name": "Living room",
                    "kind": "tv",
                    "canPlay": true,
                    "active": true,
                    "connectedAt": "2026-12-15T20:00:00Z",
                    "updatedAt": "2026-12-15T20:00:05Z",
                    "playback": {
                      "titleId": "0195a000-0000-7000-8000-000000000001",
                      "videoId": "0195a000-0000-7000-8000-000000000002",
                      "title": "Arrival",
                      "positionSeconds": 600,
                      "durationSeconds": 6960,
                      "paused": false
                    }
                  },
                  {
                    "id": "mac-1",
                    "name": "Quay on Mac",
                    "kind": "desktop",
                    "canPlay": true,
                    "active": false,
                    "connectedAt": "2026-12-15T20:00:00Z",
                    "updatedAt": "2026-12-15T20:00:00Z"
                  }
                ]
              }
            }
            """.trimIndent(),
            """{"event":"future","data":{"something":"new"}}""",
            """not json""",
            """{"event":"command","data":{"id":"c1","from":"phone","action":"seek","positionSeconds":1200}}""",
        )
    }
}
