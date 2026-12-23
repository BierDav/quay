package quay.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope
import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectDevice
import quay.data.download.masterAddress
import quay.data.model.EpisodeId
import quay.data.model.TitleId
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.sync.ProfileSyncStore
import quay.desktop.airplay.AirPlayStatus
import quay.desktop.cast.AirPlayRelay
import quay.desktop.cast.MacAirPlayConnector
import quay.desktop.cast.MacCastTargets
import quay.desktop.cast.RelayStream
import quay.desktop.pip.MacAirPlayTargets
import quay.desktop.player.StreamBandwidth
import quay.ui.player.ConnectPlayerReceiver
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.connect.ApiConnectServer
import quay.ui.shared.connect.ConnectDeviceStore
import quay.ui.shared.connect.ConnectHost
import quay.ui.shared.connect.QuayConnect
import quay.ui.shared.connect.connectDeviceName
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.prefs.Preferences
import kotlin.time.Clock

/**
 * The Mac's Quay Connect: online while signed in, its commands carried out by the shared player, or by the AirPlay TV
 * it casts to for another device ([relay]).
 */
internal class DesktopConnect(val connect: QuayConnect, val receiver: ConnectPlayerReceiver, val relay: AirPlayRelay) {
    val host = ConnectHost(connect)

    /** AirPlay in the system's menu, for the Mac's own player. */
    val cast = MacAirPlayTargets()

    /** What the Connect bar and the player's Connect card list to cast to, and what the Mac casts to for others. */
    val targets = MacCastTargets(cast, relay)
}

@Composable
internal fun rememberDesktopConnect(
    platform: DesktopPlatformBridge,
    store: ProfileSyncStore,
    scope: CoroutineScope,
): DesktopConnect {
    val connect = remember(platform) {
        val receiver = ConnectPlayerReceiver(open = platform::play)
        val identity = desktopConnectIdentity()
        val quayConnect =
            QuayConnect(identity, ApiConnectServer(platform), scope, store = DesktopWatchOn(platform.profile))
        val relay = AirPlayRelay(
            selfId = identity.id,
            link = MacAirPlayConnector,
            stream = { videoId ->
                val playback = platform.withApi { it.videos.startPlayback(videoId).body() }
                // The TV fetches the video itself, over the same connection as this Mac.
                val url = masterAddress(playback.streamUrl, surround = StreamBandwidth.allowsSurround())
                RelayStream(url, playback.positionSeconds.takeIf { it > 0 })
            },
            saveProgress = { request, status -> saveProgress(store, request, status) },
            report = quayConnect::report,
            takeOver = receiver::takeOver,
        )
        // A TV picked in the Mac's own bar plays what the Mac plays next, as Connect's play commands for the Mac do;
        // a YouTube trailer, which the TV can't fetch, still plays here.
        platform.castsInstead = { request ->
            (relay.active && !request.trailer).also { casts -> if (casts) relay.play(request) }
        }
        DesktopConnect(quayConnect, receiver, relay).also {
            it.connect.receiver = relay.receiver(receiver)
        }
    }
    DisposableEffect(connect) {
        connect.connect.start()
        onDispose {
            connect.connect.stop()
            // Signed out, say: what the Mac casts, or still connects to cast, stops with it.
            connect.relay.close()
        }
    }
    return connect
}

/** Saves how far an AirPlay TV got with [request], as the Mac's own player saves its position. */
private suspend fun saveProgress(store: ProfileSyncStore, request: PlaybackRequest, status: AirPlayStatus) {
    if (request.trailer) return
    OfflineFirstProgressRepository(store.session.database).saveProgress(
        store.profileId,
        TitleId(request.titleId),
        request.episodeId?.let(::EpisodeId),
        status.positionSeconds,
        status.durationSeconds,
        watched = status.positionSeconds >= status.durationSeconds * WATCHED_SHARE,
        now = Clock.System.now(),
    )
}

/** How much of a video counts as watched, as the player counts it. */
private const val WATCHED_SHARE = 0.9

/** This Mac as a Connect device: an ID kept in the app's preferences, named after the computer. */
private fun desktopConnectIdentity(): ConnectIdentity {
    val prefs = Preferences.userRoot().node(CONNECT_NODE)
    val id = prefs.get(KEY_DEVICE, null) ?: "mac-${UUID.randomUUID()}".also {
        prefs.put(KEY_DEVICE, it)
        runCatching { prefs.flush() }
    }
    return ConnectIdentity(id, connectDeviceName(computerName() ?: "Mac"), ConnectDevice.Kind.DESKTOP)
}

/** The device [profile] last watched on from this Mac, kept beside its Connect ID: each profile has its own. */
private class DesktopWatchOn(private val profile: String) : ConnectDeviceStore {
    private val prefs get() = Preferences.userRoot().node(CONNECT_NODE)

    override fun load(): String? = prefs.get("$KEY_WATCH_ON-$profile", null)

    override fun save(deviceId: String) {
        prefs.put("$KEY_WATCH_ON-$profile", deviceId)
        runCatching { prefs.flush() }
    }
}

/** The name macOS shows for this computer ("David's MacBook Pro"), or null if it can't be read. */
private fun computerName(): String? = runCatching {
    val process = ProcessBuilder("/usr/sbin/scutil", "--get", "ComputerName").redirectErrorStream(true).start()
    if (!process.waitFor(2, TimeUnit.SECONDS)) {
        process.destroy()
        return null
    }
    process.inputStream.bufferedReader().readText().trim().takeIf { process.exitValue() == 0 && it.isNotEmpty() }
}.getOrNull()

private const val CONNECT_NODE = "io/github/bierdav/quay/desktop/connect"
private const val KEY_DEVICE = "deviceId"
private const val KEY_WATCH_ON = "watchOn"
