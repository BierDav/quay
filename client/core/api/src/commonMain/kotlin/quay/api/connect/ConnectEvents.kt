package quay.api.connect

import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.parameter
import io.ktor.client.request.url
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import quay.api.QuayApiClient
import quay.api.generated.models.ConnectCommand
import quay.api.generated.models.ConnectDevice
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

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

    /** Current processing state for the shared library. */
    data class Processing(val videos: List<ConnectVideoProcessing>) : ConnectEvent

    /** A command for this device. */
    data class Command(val command: ConnectCommand) : ConnectEvent
}

@Serializable
data class ConnectVideoProcessing(
    val id: String,
    val titleId: String,
    val episodeId: String? = null,
    val state: String,
    val stage: String? = null,
    val progress: Double? = null,
    val durationSeconds: Double? = null,
    val playableSeconds: Double? = null,
    val createdAt: Instant,
)

@Serializable
private data class DevicesPayload(val devices: List<ConnectDevice> = emptyList())

@Serializable
private data class SocketEvent(val event: String, val data: JsonElement? = null)

/** Keeps this device online while its authenticated Quay Connect socket is open. */
suspend fun QuayApiClient.connectEvents(identity: ConnectIdentity, onEvent: suspend (ConnectEvent) -> Unit) {
    val token = connectToken?.takeIf { it.isNotBlank() } ?: throw ConnectStreamException(401)
    val scheme = if (baseUrl.startsWith("https://", ignoreCase = true)) "wss" else "ws"
    httpClient.webSocket(request = {
        url("$scheme://" + baseUrl.substringAfter("://") + QuayApiClient.CONNECT_SOCKET_PATH)
        parameter("id", identity.id)
        parameter("name", identity.name)
        parameter("kind", identity.kind.value)
        if (!identity.canPlay) parameter("canPlay", "false")
    }) {
        send(Frame.Text(token))
        readConnectEvents(incoming, onEvent)
        if (closeReason.await()?.code?.toInt() == 1008) throw ConnectStreamException(401)
    }
}

/** Reads socket events until the connection ends or its heartbeat goes silent. */
internal suspend fun readConnectEvents(frames: ReceiveChannel<Frame>, onEvent: suspend (ConnectEvent) -> Unit) {
    while (true) {
        val received = withTimeoutOrNull(STREAM_SILENCE) { frames.receiveCatching() }
            ?: throw ConnectStreamStalledException()
        received.exceptionOrNull()?.let { throw it }
        val frame = received.getOrNull() ?: return
        if (frame is Frame.Text) {
            val event = runCatching {
                QuayApiClient.QuayJson.decodeFromString(SocketEvent.serializer(), frame.readText())
            }.getOrNull()
            event?.let { parse(it.event, it.data?.toString().orEmpty()) }?.let { onEvent(it) }
        }
    }
}

/** The event stream was refused with HTTP [status]; 401 means the session is gone. */
class ConnectStreamException(val status: Int) : Exception("Connect stream refused: HTTP $status")

/** Nothing arrived on the event stream for longer than its heartbeat allows: the connection is dead. */
class ConnectStreamStalledException : Exception("Connect stream went silent")

private fun parse(name: String, data: String): ConnectEvent? = when (name) {
    "hello" -> ConnectEvent.Online

    "devices" -> runCatching {
        ConnectEvent.Devices(QuayApiClient.QuayJson.decodeFromString(DevicesPayload.serializer(), data).devices)
    }.getOrNull()

    "processing" -> runCatching {
        ConnectEvent.Processing(QuayApiClient.QuayJson.decodeFromString<List<ConnectVideoProcessing>>(data))
    }.getOrNull()

    "command" -> runCatching {
        ConnectEvent.Command(QuayApiClient.QuayJson.decodeFromString(ConnectCommand.serializer(), data))
    }.getOrNull()

    else -> null
}

/** How long the stream may stay silent before it counts as dead, on every engine: three missed heartbeats. */
internal val STREAM_SILENCE: Duration = 45.seconds
