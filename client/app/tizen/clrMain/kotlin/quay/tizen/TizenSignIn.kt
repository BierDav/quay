package quay.tizen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.tizen.auth.TizenAuth
import quay.tizen.auth.TizenAuthState
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.sign_in_server
import quay.ui.shared.IoDispatcher
import quay.ui.shared.pairing.SharedTvSignInScreen
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.screens.SharedSignInScreen

/**
 * Signing in on the TV: the code another device approves, or first the server's address when there is none. The shared
 * screen with the code has nothing to change the address with, so its button is added here.
 */
@Composable
internal fun TizenSignIn(
    auth: TizenAuth,
    signedOut: TizenAuthState.SignedOut,
    pairings: TvPairingRunner,
    scope: CoroutineScope,
    openInBrowser: (String) -> Unit,
) {
    if (signedOut.askServer) {
        // The screen's own button would say "Back to profiles"; the remote's Back leads to the code.
        val back = rememberNavigationEventState(NavigationEventInfo.None)
        NavigationBackHandler(
            back,
            isBackEnabled = signedOut.canGoBack,
            onBackCompleted = { scope.launch { auth.back() } },
        )
        SharedSignInScreen(
            server = signedOut.server,
            error = signedOut.error,
            onSignIn = { address -> withContext(IoDispatcher) { auth.useServer(address) } },
        )
        return
    }
    val pairing = remember(auth, pairings, signedOut.server) { auth.pair(pairings, signedOut.server) }
    val state by pairing.state.collectAsStateWithLifecycle()
    Box {
        SharedTvSignInScreen(
            state,
            signedOut.error,
            onOpenPairPage = openInBrowser,
            onBack = if (signedOut.canGoBack) ({ scope.launch { auth.back() } }) else null,
        )
        TextButton(
            onClick = { scope.launch { auth.changeServer() } },
            // Always enabled: TvRemoteScope gives focus once, and arrow keys don't reach a button that becomes usable later.
            // The screen's own ones wait for the code, so without this one the remote would do nothing.
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
        ) {
            Text(quayString(Res.string.sign_in_server))
        }
    }
}
