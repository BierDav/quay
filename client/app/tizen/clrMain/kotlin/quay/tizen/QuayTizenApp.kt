package quay.tizen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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
            FocusEachScreen(authState::class)
            when (val state = authState) {
                TizenAuthState.Starting -> SharedLoadingScreen()
                is TizenAuthState.ChoosingProfile -> ProfileGate(DeviceProfiles(state.profiles, profileActions), state.error)
                is TizenAuthState.SignedOut ->
                    TizenSignIn(auth, state, pairings, scope, openInBrowser = { tizen.uriHandler.openUri(it) })

                // TODO(quay-integration): QuayApp.
                is TizenAuthState.SignedIn -> PagesMissing(state.name, onProfiles = { scope.launch { auth.showProfiles() } })
            }
        }
    }
}

/** Stands in for Quay's pages, which DotKt can't open yet (docs/tizen-dotnet.md#dotkt-bugs-that-quays-code-runs-into). */
@Composable
private fun PagesMissing(name: String, onProfiles: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Signed in as $name", style = MaterialTheme.typography.headlineMedium)
            Text(
                "This is an early version of Quay for Samsung TVs. It can't show films and series yet.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onProfiles) { Text("Profiles") }
        }
    }
}

/**
 * Gives focus to the first element of each new [screen]. TvRemoteScope does that only once while nothing has focus, so after
 * a loading screen, which has nothing to focus, the arrow keys would do nothing. Where something has focus already, this
 * changes nothing.
 */
@Composable
private fun FocusEachScreen(screen: Any) {
    val focus = LocalFocusManager.current
    LaunchedEffect(screen) {
        // The screen is laid out in the first frame; TvRemoteScope acts in the second.
        repeat(FRAMES_TO_FOCUS) { withFrameNanos {} }
        focus.moveFocus(FocusDirection.Enter)
    }
}

private const val FRAMES_TO_FOCUS = 3
