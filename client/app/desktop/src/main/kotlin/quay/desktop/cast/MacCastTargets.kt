package quay.desktop.cast

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import quay.desktop.airplay.AirPlayCredentialStore
import quay.desktop.airplay.AirPlayDiscovery
import quay.desktop.airplay.AirPlayPinPairing
import quay.desktop.airplay.AirPlayReceiver
import quay.desktop.airplay.AirPlaySession
import quay.desktop.airplay.AirPlayStatus
import quay.desktop.pip.MacAirPlayTargets
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.connect.CastOutcome
import quay.ui.shared.connect.CastTarget
import quay.ui.shared.connect.ConnectCastTargets
import quay.ui.shared.connect.SharedReceivers
import java.net.NetworkInterface
import java.util.prefs.Preferences

/**
 * What the Mac casts to: on its own, the system's AirPlay menu for its own player ([airPlay]); for the profile's other
 * devices, each AirPlay TV on the network by name, which the Mac plays on itself ([relay]).
 */
@Stable
internal class MacCastTargets(val airPlay: MacAirPlayTargets, val relay: AirPlayRelay) : ConnectCastTargets {
    @Composable
    override fun targets(): List<CastTarget> = airPlay.targets()

    override fun pick(target: CastTarget) = airPlay.pick(target)

    @Composable
    override fun casting(): Boolean = airPlay.casting() || relay.active

    @Composable
    override fun shared(): SharedReceivers {
        relay.Watch()
        return relay.shared()
    }

    override fun cast(receiverId: String, next: PlaybackRequest?, from: String?): CastOutcome =
        relay.cast(receiverId, next, from)

    override fun pair(receiverId: String, code: String?) = relay.pair(receiverId, code)
}

/** [AirPlayConnector] over Quay's own AirPlay sender, its pairings kept in the app's preferences. */
internal object MacAirPlayConnector : AirPlayConnector {
    override suspend fun browse(): List<AirPlayReceiver> = AirPlayDiscovery.browse()

    override fun isThisMac(receiver: AirPlayReceiver): Boolean = receiver.host in localAddresses()

    override suspend fun open(receiver: AirPlayReceiver): AirPlayLink =
        SessionLink(AirPlaySession.open(receiver, PreferencesCredentialStore))

    override fun pin(receiver: AirPlayReceiver): AirPlayPin {
        val pairing = AirPlayPinPairing(receiver, PreferencesCredentialStore)
        return object : AirPlayPin {
            override suspend fun start() = pairing.start()

            override suspend fun finish(pin: String) = pairing.finish(pin)

            override fun close() = pairing.close()
        }
    }

    /** This Mac's own addresses, so its own AirPlay receiver is not offered. */
    private fun localAddresses(): Set<String> = runCatching {
        NetworkInterface.networkInterfaces().flatMap { it.inetAddresses() }.map { it.hostAddress }.toList().toSet()
    }.getOrDefault(emptySet())
}

/** One TV's [AirPlaySession], as [AirPlayRelay] uses it. */
private class SessionLink(private val session: AirPlaySession) : AirPlayLink {
    override suspend fun play(url: String, startSeconds: Double) = session.play(url, startSeconds)

    override suspend fun status(): AirPlayStatus? = session.status()

    override suspend fun pause() = session.pause()

    override suspend fun resume() = session.resume()

    override suspend fun seek(seconds: Double) = session.seek(seconds)

    override suspend fun stop() = session.stop()

    override fun close() = session.close()
}

/** Each TV's pairing, kept beside the Mac's other preferences. */
private object PreferencesCredentialStore : AirPlayCredentialStore {
    private val prefs get() = Preferences.userRoot().node(AIRPLAY_NODE)

    override fun load(receiverId: String): String? = prefs.get(key(receiverId), null)

    override fun save(receiverId: String, credentials: String) {
        prefs.put(key(receiverId), credentials)
        runCatching { prefs.flush() }
    }

    override fun forget(receiverId: String) {
        prefs.remove(key(receiverId))
        runCatching { prefs.flush() }
    }

    /** A preference key for [receiverId] (an AirPlay device ID such as `02:00:00:10:86:56`), within its limit. */
    private fun key(receiverId: String) = receiverId.take(Preferences.MAX_KEY_LENGTH)

    private const val AIRPLAY_NODE = "io/github/bierdav/quay/desktop/airplay"
}
