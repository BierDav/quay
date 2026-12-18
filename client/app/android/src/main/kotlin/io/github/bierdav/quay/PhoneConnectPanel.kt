package io.github.bierdav.quay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import quay.ui.player.playerInk
import quay.ui.shared.connect.ConnectPlayerList

/**
 * The phone player's Connect card, behind its one Connect button: the Connect bar's own list, the profile's Quay
 * devices (picking one moves playback there at the same position) and the Cast devices, the phone's own and those
 * another device reaches. Any pick closes the card.
 */
@Composable
internal fun PhoneConnectPanel(close: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as QuayApplication
    val host by app.connect.host.collectAsStateWithLifecycle()
    val cast = remember(context) { PhoneCastTargets(context) }
    host?.connect?.let { connect -> ConnectPlayerList(connect, cast, close, playerInk) }
}
