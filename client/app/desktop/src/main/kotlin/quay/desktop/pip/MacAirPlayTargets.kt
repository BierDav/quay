package quay.desktop.pip

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Airplay
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import quay.api.generated.models.ConnectCastReceiver
import quay.desktop.MacNative
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_airplay_any
import quay.ui.resources.connect_airplay_connected
import quay.ui.resources.connect_airplay_kind
import quay.ui.resources.connect_airplay_next
import quay.ui.shared.connect.CastTarget
import quay.ui.shared.connect.ConnectCastTargets
import quay.ui.shared.connect.SharedReceivers

/**
 * The system's AirPlay in the Connect list (the bar's and the player's card) while Quay itself finds no TV
 * ([quay.desktop.cast.MacCastTargets]): one row while AVRouteDetector sees a receiver, as
 * macOS names no receivers to apps (AVRouteDetector only tells whether there are any; the private list behind the
 * system's own menu needs entitlements only Apple's apps have). Picking it opens the system's AirPlay menu with the
 * open player's AVPlayer attached, so the video itself plays on the receiver the menu picks; the row shows selected
 * while it does, and this Mac is then the one to watch on.
 *
 * With no video open, the menu could only route this Mac's audio. So the pick instead waits for the next video
 * ([armed]): the Mac is the one to watch on meanwhile, and the menu opens as soon as that video's player is up
 * (`AirPlayWhenReady`). Picking the row again forgets it.
 *
 * The profile's other devices see the same row through this Mac ([shared]); picking it there plays what they play here
 * and opens the menu on this Mac, where someone picks the receiver: nothing public routes to one unasked.
 */
@Stable
internal class MacAirPlayTargets : ConnectCastTargets {
    private val supported = MacNative.loaded && runCatching { MacPip.airPlaySupported() }.getOrDefault(false)

    /** The open player's AirPlay; null while no player is open. */
    var player by mutableStateOf<MacAirPlay?>(null)

    /** AirPlay picked for a video still to come; [Armed.skip] is the player that was open then, being replaced. */
    var armed by mutableStateOf<Armed?>(null)

    private var routesAvailable by mutableStateOf(false)

    private val active: Boolean get() = player?.isActive == true

    /** Whether AirPlay plays the open player's video, or is picked for the next one. */
    val inUse: Boolean get() = active || armed != null

    /** Whether the row shows: there is something to pick, or AirPlay is picked. */
    private val shows: Boolean get() = supported && (routesAvailable || active || armed != null)

    @Composable
    override fun casting(): Boolean {
        if (supported) {
            MacRouteDetection.Watch()
            LaunchedEffect(this) {
                while (true) {
                    routesAvailable = MacPip.airPlayRoutesAvailable()
                    delay(REFRESH_INTERVAL_MS)
                }
            }
        }
        return active || armed != null
    }

    @Composable
    override fun targets(): List<CastTarget> {
        if (!shows) return emptyList()
        val detail = when {
            active -> Res.string.connect_airplay_connected
            armed != null -> Res.string.connect_airplay_next
            else -> Res.string.connect_airplay_any
        }
        return listOf(
            CastTarget(
                id = AIRPLAY,
                name = quayString(Res.string.connect_airplay_kind),
                detail = quayString(detail),
                icon = Icons.Rounded.Airplay,
                selected = active || armed != null,
                kind = ConnectCastReceiver.Kind.AIRPLAY,
            ),
        )
    }

    override fun pick(target: CastTarget) {
        val open = player
        when {
            // Also while it plays there: the menu is where AirPlay switches receiver or stops.
            open != null && open.hasSession -> open.showPickerAtMouse()

            armed != null -> armed = null

            else -> armed = Armed(skip = null)
        }
    }

    @Composable
    override fun shared(): SharedReceivers {
        if (!supported || !(routesAvailable || active)) return SharedReceivers()
        val name = quayString(Res.string.connect_airplay_kind)
        return SharedReceivers(
            receivers = listOf(ConnectCastReceiver(id = AIRPLAY, kind = ConnectCastReceiver.Kind.AIRPLAY, name = name)),
            casting = AIRPLAY.takeIf { active },
        )
    }

    /**
     * Arrives off the main thread, so it only arms AirPlay: the player opens the menu on its own thread
     * (`AirPlayWhenReady`), the open one now or, when a video follows, the one that video replaces it with.
     */
    override fun castTo(receiverId: String, playsNext: Boolean): Boolean {
        if (!supported || receiverId != AIRPLAY) return false
        val open = player
        if (!playsNext && open?.isActive == true) return true
        armed = Armed(skip = open.takeIf { playsNext })
        return true
    }

    /** AirPlay picked for the next video; [skip] is the player it does not mean, which that video replaces. */
    class Armed(val skip: MacAirPlay?)

    private companion object {
        const val AIRPLAY = "airplay"
        const val REFRESH_INTERVAL_MS = 2_000L
    }
}
