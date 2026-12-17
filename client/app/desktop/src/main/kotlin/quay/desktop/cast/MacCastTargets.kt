package quay.desktop.cast

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Airplay
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import quay.api.generated.models.ConnectCastReceiver
import quay.desktop.airplay.AirPlayCredentialStore
import quay.desktop.airplay.AirPlayDiscovery
import quay.desktop.airplay.AirPlayPinPairing
import quay.desktop.airplay.AirPlayReceiver
import quay.desktop.airplay.AirPlaySession
import quay.desktop.airplay.AirPlayStatus
import quay.desktop.pip.MacAirPlayTargets
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_airplay_connected
import quay.ui.resources.connect_airplay_kind
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.connect.CastOutcome
import quay.ui.shared.connect.CastTarget
import quay.ui.shared.connect.ConnectCastTargets
import quay.ui.shared.connect.SharedReceivers
import java.net.NetworkInterface
import java.util.prefs.Preferences

/**
 * What the Mac casts to: each AirPlay TV on the network by name, which the Mac plays on itself ([relay]), for itself
 * as for the profile's other devices. While Quay finds no TV of its own, or the system's AirPlay plays the video, the
 * Mac also offers the system's AirPlay menu for its player ([airPlay]), where macOS may know one Quay can't reach.
 */
@Stable
internal class MacCastTargets(val airPlay: MacAirPlayTargets, val relay: AirPlayRelay) : ConnectCastTargets {
    @Composable
    override fun targets(): List<CastTarget> {
        val tvs = relay.receivers
        // The system's menu while Quay finds no TV, and while it plays there: it is also where AirPlay switches back.
        val system = if (tvs.isEmpty() || airPlay.inUse) airPlay.targets() else emptyList()
        val casting = relay.target?.id
        val airPlayName = quayString(Res.string.connect_airplay_kind)
        val playing = quayString(Res.string.connect_airplay_connected)
        return system + tvs.map { tv ->
            CastTarget(
                id = tv.id,
                name = tv.name,
                detail = if (tv.id == casting && relay.playing != null) playing else airPlayName,
                icon = Icons.Rounded.Airplay,
                selected = tv.id == casting,
                kind = ConnectCastReceiver.Kind.AIRPLAY,
            )
        }
    }

    /**
     * A TV plays what the Mac plays, or what it plays next, from here; picked again, it stops. The Mac itself asks
     * for the code a TV shows the first time, as any device that picks one through it does.
     */
    override fun pick(target: CastTarget) {
        when {
            relay.receivers.none { it.id == target.id } -> airPlay.pick(target)
            relay.target?.id == target.id -> relay.stop()
            else -> relay.cast(target.id, next = null, from = null)
        }
    }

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
