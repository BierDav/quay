package io.github.bierdav.quay

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.mediarouter.app.MediaRouteControllerDialog
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import quay.api.generated.models.ConnectCastReceiver
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_cast_connected
import quay.ui.resources.connect_cast_connecting
import quay.ui.resources.connect_cast_kind
import quay.ui.shared.connect.CastTarget
import quay.ui.shared.connect.ConnectCastTargets
import quay.ui.shared.connect.SharedReceivers

/**
 * The Cast devices on the network, for the Connect bar's own section and the player's Connect card: every Cast route
 * MediaRouter finds while the list shows, by name. Picking one starts a Cast session there, which the phone player's
 * [PhoneCast] player follows: what plays on the phone moves over, and what plays next starts there. Picking the
 * connected one shows the Cast controller, to stop casting. None where Cast is unavailable (no Google Play services).
 *
 * The routes the phone knows of without looking harder (MediaRouter's passive discovery) are offered to the profile's
 * other devices too ([shared]); one picked there is selected here ([castTo]), as if picked on the phone.
 */
@Stable
internal class PhoneCastTargets(private val context: Context) : ConnectCastTargets {
    private val router by lazy { MediaRouter.getInstance(context) }

    @Composable
    override fun casting(): Boolean = rememberCastAvailability().connected

    @Composable
    override fun targets(): List<CastTarget> {
        val selector = remember { PhoneCast.context(context)?.mergedSelector } ?: return emptyList()
        var routes by remember { mutableStateOf(castRoutes(selector)) }
        DisposableEffect(selector) {
            val callback = RouteChanges { routes = castRoutes(selector) }
            // Discovery runs only while the list shows: it costs battery and network.
            router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
            routes = castRoutes(selector)
            onDispose { router.removeCallback(callback) }
        }
        val kind = quayString(Res.string.connect_cast_kind)
        val connecting = quayString(Res.string.connect_cast_connecting)
        val connected = quayString(Res.string.connect_cast_connected)
        return routes.map { route ->
            CastTarget(
                id = route.id,
                name = route.name,
                detail = when (route.state) {
                    RouteState.CONNECTED -> connected
                    RouteState.CONNECTING -> connecting
                    RouteState.IDLE -> kind
                },
                icon = if (route.state == RouteState.IDLE) Icons.Rounded.Cast else Icons.Rounded.CastConnected,
                selected = route.state != RouteState.IDLE,
                kind = ConnectCastReceiver.Kind.CHROMECAST,
            )
        }
    }

    @Composable
    override fun shared(): SharedReceivers {
        val selector = remember { PhoneCast.context(context)?.mergedSelector } ?: return SharedReceivers()
        var routes by remember { mutableStateOf(castRoutes(selector)) }
        DisposableEffect(selector) {
            val callback = RouteChanges { routes = castRoutes(selector) }
            // Passive: only what MediaRouter and the Cast SDK find anyway, which costs nothing more.
            router.addCallback(selector, callback, 0)
            routes = castRoutes(selector)
            onDispose { router.removeCallback(callback) }
        }
        val shareable = routes.filter { it.id.length <= MAX_SHARED_ID }
        SideEffect { sharedIds = shareable.mapTo(mutableSetOf()) { it.id } }
        return SharedReceivers(
            receivers = shareable.map {
                ConnectCastReceiver(
                    id = it.id,
                    kind = ConnectCastReceiver.Kind.CHROMECAST,
                    name = it.name.take(MAX_NAME),
                )
            },
            casting = shareable.firstOrNull { it.state == RouteState.CONNECTED }?.id,
        )
    }

    /** The routes [shared] offers, for [castTo], which may not touch MediaRouter off the main thread. */
    @Volatile
    private var sharedIds: Set<String> = emptySet()

    private val main = Handler(Looper.getMainLooper())

    /** Arrives off the main thread: selects the route on it, as a pick on the phone would. */
    override fun castTo(receiverId: String, playsNext: Boolean): Boolean {
        if (receiverId !in sharedIds) return false
        main.post {
            router.routes.firstOrNull { it.id == receiverId }?.takeUnless { it.isSelected }?.let(router::selectRoute)
        }
        return true
    }

    override fun pick(target: CastTarget) {
        val route = router.routes.firstOrNull { it.id == target.id } ?: return
        if (route.isSelected) {
            MediaRouteControllerDialog(context, R.style.Theme_Quay_CastDialog).show()
        } else {
            router.selectRoute(route)
        }
    }

    /** The Cast routes that are there now, as the list shows them. */
    private fun castRoutes(selector: MediaRouteSelector): List<CastRoute> = router.routes
        // Not the phone's own speaker or a Bluetooth headset: those are never Cast devices.
        .filter { !it.isDefault && !it.isBluetooth }
        .filter { it.isEnabled && it.matchesSelector(selector) }
        .map { route ->
            val state = when {
                route.connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTING -> RouteState.CONNECTING
                route.isSelected -> RouteState.CONNECTED
                else -> RouteState.IDLE
            }
            CastRoute(route.id, route.name, state)
        }
}

/** The longest route ID and name the server takes. */
private const val MAX_SHARED_ID = 256
private const val MAX_NAME = 80

private enum class RouteState { IDLE, CONNECTING, CONNECTED }

/** One Cast route as it was when the list last looked: MediaRouter's own objects change under it. */
private data class CastRoute(val id: String, val name: String, val state: RouteState)

/** Calls [changed] whenever MediaRouter's routes or their selection change. */
private class RouteChanges(private val changed: () -> Unit) : MediaRouter.Callback() {
    override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = changed()

    override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = changed()

    override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = changed()

    override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) = changed()

    override fun onRouteUnselected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) = changed()
}
