package quay.api.connect

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import quay.api.QuayApiClient
import quay.api.generated.models.ConnectCommand
import quay.api.generated.models.ConnectDevice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ConnectEventsTest {
    @Test
    fun `reads devices and commands from the stream and introduces the device`() = runTest {
        var query: String? = null
        var auth: String? = null
        val engine = MockEngine { request ->
            query = request.url.encodedQuery
            auth = request.headers[HttpHeaders.Authorization]
            respond(
                content = STREAM,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }
        val client = QuayApiClient("https://quay.example.test", { "tok" }, engine)
        val events = mutableListOf<ConnectEvent>()

        client.connectEvents(ConnectIdentity("mac-1", "Quay on Mac", ConnectDevice.Kind.DESKTOP)) { events += it }

        assertEquals("id=mac-1&name=Quay+on+Mac&kind=desktop", query)
        assertEquals("Bearer tok", auth)
        assertEquals(3, events.size, "hello, devices, command; the unknown event and the bad one are skipped")
        assertIs<ConnectEvent.Online>(events[0])
        val devices = assertIs<ConnectEvent.Devices>(events[1]).devices
        assertEquals(listOf("tv", "mac-1"), devices.map { it.id })
        assertEquals("Arrival", devices[0].playback?.title)
        assertEquals(true, devices[0].active)
        val command = assertIs<ConnectEvent.Command>(events[2]).command
        assertEquals(ConnectCommand.Action.SEEK, command.action)
        assertEquals(1200.0, command.positionSeconds)
        client.close()
    }

    private companion object {
        val STREAM = """
            event: hello
            data: {"deviceId":"mac-1"}

            : ping

            event: devices
            data: {"devices":[{"id":"tv","name":"Living room","kind":"tv","canPlay":true,"active":true,"connectedAt":"2026-12-15T20:00:00Z","updatedAt":"2026-12-15T20:00:05Z","playback":{"titleId":"0195a000-0000-7000-8000-000000000001","videoId":"0195a000-0000-7000-8000-000000000002","title":"Arrival","positionSeconds":600,"durationSeconds":6960,"paused":false}},{"id":"mac-1","name":"Quay on Mac","kind":"desktop","canPlay":true,"active":false,"connectedAt":"2026-12-15T20:00:00Z","updatedAt":"2026-12-15T20:00:00Z"}]}

            event: future
            data: {"something":"new"}

            event: command
            data: not json

            event: command
            data: {"id":"c1","from":"phone","action":"seek","positionSeconds":1200}

        """.trimIndent() + "\n"
    }
}
