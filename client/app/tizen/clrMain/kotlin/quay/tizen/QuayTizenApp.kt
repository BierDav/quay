package quay.tizen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import quay.tizen.auth.TizenAuth
import quay.tizen.auth.TizenAuthState
import quay.ui.i18n.InMemoryLanguageStore
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalizedQuayTheme
import quay.ui.shared.IoDispatcher
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileGate
import quay.ui.shared.screens.SharedLoadingScreen

/**
 * The root the Tizen host composes into its window: signing in and picking a profile. [scope] outlives the screens and runs
 * off the thread that draws, which must not wait for files or the network.
 * Next (docs/tizen-dotnet.md#next-steps): a platform bridge like WebPlatformBridge, and QuayApp with TvWindowInsets.
 */
@Composable
fun QuayTizenApp(tizen: QuayTizenRemote, auth: TizenAuth, scope: CoroutineScope) {
    // TODO(quay-integration): keep the choice in Tizen's Preference store instead of memory.
    val languageSettings = remember { LanguageSettings(InMemoryLanguageStore()) }
    val pairings = remember(scope) { TvPairingRunner(scope) }
    val profileActions = remember(auth, scope) { auth.actions(scope) }
    LaunchedEffect(auth) { withContext(IoDispatcher) { auth.start() } }
    LaunchedEffect(auth) { withContext(IoDispatcher) { auth.keepAvatars() } }
    val authState by auth.state.collectAsStateWithLifecycle()
    LocalizedQuayTheme(languageSettings) {
        TvHost(tizen) {
            when (val state = authState) {
                TizenAuthState.Starting -> SharedLoadingScreen()
                is TizenAuthState.ChoosingProfile -> ProfileGate(DeviceProfiles(state.profiles, profileActions), state.error)
                is TizenAuthState.SignedOut ->
                    TizenSignIn(auth, state, pairings, scope, openInBrowser = { tizen.uriHandler.openUri(it) })

                // TODO(quay-integration): QuayApp.
                is TizenAuthState.SignedIn -> SharedLoadingScreen()
            }
        }
    }
}
