package quay.web.cast

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_cast_any
import quay.ui.resources.connect_cast_connected
import quay.ui.resources.connect_cast_connecting
import quay.ui.resources.connect_cast_kind
import quay.ui.shared.connect.CastTarget
import quay.ui.shared.connect.ConnectCastTargets

/**
 * Google Cast in the Connect bar's own section, where the browser has it (Chromium with the Cast SDK). The SDK
 * names no devices before one is picked, so it is one row that opens Chrome's device picker; the session it starts
 * is the one the page's player plays on, now or once a video plays ([BrowserCast.join]). While connected the row
 * names the receiver and opens the picker again, to stop casting.
 */
@Stable
internal class WebCastTargets : ConnectCastTargets {
    /** The SDK while the bar lists devices; the picker is the SDK's own, whichever player asked. */
    private var cast: BrowserCast? = null

    @Composable
    override fun casting(): Boolean = rememberBrowserCast(media = { null }).let { it.isConnected && it.pickedHere }

    @Composable
    override fun targets(): List<CastTarget> {
        val cast = rememberBrowserCast(media = { null })
        SideEffect { this.cast = cast }
        if (!cast.isAvailable) return emptyList()
        val detail = when (cast.state) {
            CastState.CONNECTED -> cast.deviceName ?: quayString(Res.string.connect_cast_connected)
            CastState.CONNECTING -> quayString(Res.string.connect_cast_connecting)
            else -> quayString(Res.string.connect_cast_any)
        }
        return listOf(
            CastTarget(
                id = GOOGLE_CAST,
                name = quayString(Res.string.connect_cast_kind),
                detail = detail,
                icon = if (cast.isConnected) Icons.Rounded.CastConnected else Icons.Rounded.Cast,
                selected = cast.isConnected,
            ),
        )
    }

    override fun pick(target: CastTarget) {
        cast?.requestSession()
    }

    private companion object {
        const val GOOGLE_CAST = "google-cast"
    }
}
