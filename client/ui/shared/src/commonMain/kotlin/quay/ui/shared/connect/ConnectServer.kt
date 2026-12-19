package quay.ui.shared.connect

import quay.api.QuayApiClient
import quay.api.connect.ConnectEvent
import quay.api.connect.ConnectIdentity
import quay.api.connect.connectEvents
import quay.api.generated.models.ActivateDeviceInputBody
import quay.api.generated.models.ConnectPlayback
import quay.api.generated.models.ReportPlaybackInputBody
import quay.api.generated.models.ReportReceiversInputBody
import quay.api.generated.models.SendConnectCommandInputBody
import quay.api.generated.models.TransferPlaybackInputBody
import quay.ui.shared.QuayPlatformBridge

/** Thrown when the server refuses a Connect request, e.g. because the device went offline. */
class ConnectException(message: String) : Exception(message)

/** The server side of Quay Connect, as [QuayConnect] uses it; [ApiConnectServer] in the apps, a fake in tests. */
interface ConnectServer {
    /** Keeps this device online, handing every event to [onEvent], until the stream ends. */
    suspend fun stream(identity: ConnectIdentity, onEvent: suspend (ConnectEvent) -> Unit)

    suspend fun report(deviceId: String, playback: ConnectPlayback?)

    /** Advertises a local session only if playback on the profile is vacant. */
    suspend fun claim(deviceId: String, playback: ConnectPlayback): Boolean {
        report(deviceId, playback)
        return true
    }

    suspend fun send(target: String, command: SendConnectCommandInputBody)

    suspend fun activate(deviceId: String)

    suspend fun transfer(from: String, to: String)

    /** Tells the others which receivers this device reaches ([QuayConnect.shareReceivers]). */
    suspend fun receivers(deviceId: String, body: ReportReceiversInputBody)
}

/** [ConnectServer] over the signed-in profile's API client, which [withApi] lends for each call. */
class ApiConnectServer(private val withApi: suspend (suspend (QuayApiClient) -> Unit) -> Unit) : ConnectServer {
    constructor(platform: QuayPlatformBridge) : this({ block -> platform.withApi(block) })

    override suspend fun stream(identity: ConnectIdentity, onEvent: suspend (ConnectEvent) -> Unit) =
        withApi { client -> client.connectEvents(identity, onEvent) }

    override suspend fun report(deviceId: String, playback: ConnectPlayback?) = withApi { client ->
        check(client.connect.reportConnectPlayback(deviceId, ReportPlaybackInputBody(playback = playback)).success)
    }

    override suspend fun claim(deviceId: String, playback: ConnectPlayback): Boolean {
        var claimed = false
        withApi { client ->
            val response = client.connect.reportConnectPlayback(
                deviceId,
                ReportPlaybackInputBody(playback = playback, onlyIfIdle = true),
            )
            if (response.status != 409) {
                check(response.success)
                claimed = true
            }
        }
        return claimed
    }

    override suspend fun send(target: String, command: SendConnectCommandInputBody) = withApi { client ->
        val response = client.connect.sendConnectCommand(target, command)
        if (!response.success) throw ConnectException("The device did not take the command (${response.status}).")
    }

    override suspend fun activate(deviceId: String) = withApi { client ->
        val response = client.connect.activateConnectDevice(ActivateDeviceInputBody(deviceId))
        if (!response.success) throw ConnectException("Could not switch to that device (${response.status}).")
    }

    override suspend fun transfer(from: String, to: String) = withApi { client ->
        val response = client.connect.transferConnectPlayback(TransferPlaybackInputBody(from = from, to = to))
        if (!response.success) throw ConnectException("Could not move playback (${response.status}).")
    }

    override suspend fun receivers(deviceId: String, body: ReportReceiversInputBody) = withApi { client ->
        check(client.connect.reportConnectReceivers(deviceId, body).success)
    }

    private fun check(success: Boolean) {
        if (!success) throw ConnectException("The server refused the report.")
    }
}
