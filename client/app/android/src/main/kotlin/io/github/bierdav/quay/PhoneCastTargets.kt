package io.github.bierdav.quay

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.mediarouter.app.MediaRouteControllerDialog
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_cast_connected
import quay.ui.resources.connect_cast_connecting
import quay.ui.resources.connect_cast_kind
import quay.ui.shared.connect.CastTarget
import quay.ui.shared.connect.ConnectCastTargets

/**
 * The Cast devices on the network, for the Connect bar's own section: every Cast route MediaRouter finds while the
 * bar lists devices, by name. Picking one starts a Cast session there, which the phone player's [PhoneCast] player
 * follows: what plays on the phone moves over, and what plays next starts there. Picking the connected one shows
 * the Cast controller, to stop casting. None where Cast is unavailable (no Google Play services).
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
            )
        }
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
