package quay.api.connect

import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import quay.api.QuayApiClient
import quay.api.generated.models.ConnectCommand
import quay.api.generated.models.ConnectDevice
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How an app introduces itself to Quay Connect: a stable [id], a [name] people recognise, and its [kind]. */
data class ConnectIdentity(
    val id: String,
    val name: String,
    val kind: ConnectDevice.Kind,
    /** False for an app that only controls others. */
    val canPlay: Boolean = true,
)

/** What arrives on a device's Connect stream. */
sealed interface ConnectEvent {
    /** The stream is open: the device is online. */
    data object Online : ConnectEvent

    /** Every online device of the profile, the active one first. */
    data class Devices(val devices: List<ConnectDevice>) : ConnectEvent

    /** A command for this device. */
    data class Command(val command: ConnectCommand) : ConnectEvent
}

@Serializable
private data class DevicesPayload(val devices: List<ConnectDevice> = emptyList())

/**
 * Opens this device's Connect event stream and hands every event to [onEvent] until the stream ends: the server
 * went away, the connection dropped, or the caller was cancelled. The device is online for exactly that long.
 * Unknown events are skipped, so an older app keeps working against a newer server.
 *
 * The stream is read line by line from a plain streaming GET rather than Ktor's SSE plugin, which only runs on
 * engines that declare SSE support.
 */
suspend fun QuayApiClient.connectEvents(identity: ConnectIdentity, onEvent: suspend (ConnectEvent) -> Unit) {
    httpClient.prepareGet("$baseUrl/v1/connect/events") {
        parameter("id", identity.id)
        parameter("name", identity.name)
        parameter("kind", identity.kind.value)
        if (!identity.canPlay) parameter("canPlay", "false")
        header(HttpHeaders.Accept, "text/event-stream")
        // The stream lasts as long as the app runs; the server's 15 s heartbeat keeps the socket busy.
        timeout {
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            socketTimeoutMillis = STREAM_SOCKET_TIMEOUT_MS
        }
    }.execute { response ->
        if (!response.status.isSuccess()) throw ConnectStreamException(response.status.value)
        readConnectEvents(response.bodyAsChannel(), onEvent)
    }
}

/** Reads events from an open stream [channel] until it ends, or throws once it stays silent too long. */
internal suspend fun readConnectEvents(channel: ByteReadChannel, onEvent: suspend (ConnectEvent) -> Unit) {
    val parser = ServerSentEvents()
    while (true) {
        // The browser's Fetch engine has no socket timeout, so watch for silence here: the server writes at
        // least a heartbeat line every 15 s.
        val read = withTimeoutOrNull(STREAM_SILENCE) { Line(channel.readUTF8Line()) }
            ?: throw ConnectStreamStalledException()
        val line = read.text ?: break
        parser.line(line)?.let { (name, data) -> parse(name, data)?.let { onEvent(it) } }
    }
}

/** The event stream was refused with HTTP [status]; 401 means the session is gone. */
class ConnectStreamException(val status: Int) : Exception("Connect stream refused: HTTP $status")

/** Nothing arrived on the event stream for longer than its heartbeat allows: the connection is dead. */
class ConnectStreamStalledException : Exception("Connect stream went silent")

/** One line read from the stream; [text] is null at its end. */
private class Line(val text: String?)

private fun parse(name: String, data: String): ConnectEvent? = when (name) {
    "hello" -> ConnectEvent.Online

    "devices" -> runCatching {
        ConnectEvent.Devices(QuayApiClient.QuayJson.decodeFromString(DevicesPayload.serializer(), data).devices)
    }.getOrNull()

    "command" -> runCatching {
        ConnectEvent.Command(QuayApiClient.QuayJson.decodeFromString(ConnectCommand.serializer(), data))
    }.getOrNull()

    else -> null
}

/** The `text/event-stream` format, one line at a time: an event is complete at its blank line. */
internal class ServerSentEvents {
    private var name = "message"
    private val data = StringBuilder()

    /** Takes one [line]; returns the event's name and data when the line completes one. */
    fun line(line: String): Pair<String, String>? {
        when {
            line.isEmpty() -> {
                val event = if (data.isEmpty()) null else name to data.toString().removeSuffix("\n")
                name = "message"
                data.clear()
                return event
            }

            line.startsWith(":") -> Unit

            else -> {
                val field = line.substringBefore(':')
                val value = line.substringAfter(':', "").removePrefix(" ")
                when (field) {
                    "event" -> name = value
                    "data" -> data.append(value).append('\n')
                }
            }
        }
        return null
    }
}

/** Two missed heartbeats and then some: the stream counts as dead. */
private const val STREAM_SOCKET_TIMEOUT_MS = 40_000L

/** How long the stream may stay silent before it counts as dead, on every engine: three missed heartbeats. */
internal val STREAM_SILENCE: Duration = 45.seconds
