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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import quay.tizen.auth.TizenAuth
import quay.tizen.auth.TizenAuthState
import quay.ui.i18n.InMemoryLanguageStore
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalizedQuayTheme
import quay.ui.shared.IoDispatcher
import quay.ui.shared.QuayApp
import quay.ui.shared.QuaySession
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.UiStateStorage
import quay.ui.shared.restore.uiStateKey
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileGate
import quay.ui.shared.screens.SharedLoadingScreen
import quay.ui.shared.tv.TvPlayerDockHost

/**
 * The root the Tizen host composes into its window: signing in, picking a profile, and Quay's pages. [scope] outlives the
 * screens and runs off the thread that draws, which must not wait for files or the network.
 */
@Composable
fun QuayTizenApp(tizen: QuayTizenRemote, auth: TizenAuth, uiStates: UiStateStorage, scope: CoroutineScope) {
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

                is TizenAuthState.SignedIn -> Pages(tizen, auth, state, uiStates, profileActions)
            }
        }
    }
}

/** Quay's pages for the profile that is open, as WebApp in app/web's `Main.kt`. */
@Composable
private fun Pages(tizen: QuayTizenRemote, auth: TizenAuth, state: TizenAuthState.SignedIn, uiStates: UiStateStorage, actions: ProfileActions) {
    val profiles by auth.profiles.collectAsStateWithLifecycle()
    val home = remember(auth) { HomeViewModel(auth.library) }
    val platform = remember(state.store) {
        TizenPlatformBridge(auth, state.store.profileId.value) { tizen.uriHandler.openUri(it) }
    }
    val uiState = remember(state.store) { UiStateKeeper(uiStates, uiStateKey(state.server, state.store.profileId.value)) }
    TvPlayerDockHost(dock = platform.playerDock, player = { PlayerMissing(platform) }) {
        QuayApp(
            homeViewModel = home,
            session = QuaySession(
                name = state.name,
                server = state.server,
                store = state.store,
                library = auth.library,
                error = state.error,
                profiles = DeviceProfiles(profiles, actions),
            ),
            platform = platform,
            applyTheme = false,
            // The same gap above the rail's first item as below the last, as in the browser.
            railTopPadding = 19.5.dp,
            windowInsets = TvWindowInsets,
            uiState = uiState,
        )
    }
}

/** Stands in for the player, which isn't wired yet (docs/tizen-dotnet.md#next-steps). Back closes it. */
@Composable
private fun PlayerMissing(platform: TizenPlatformBridge) {
    val request by platform.nowPlaying.collectAsStateWithLifecycle()
    val title = request?.title ?: return
    val back = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(back, isBackEnabled = true, onBackCompleted = platform::closePlayer)
    val button = remember { FocusRequester() }
    LaunchedEffect(request) { button.requestFocus() }
    Surface(Modifier.fillMaxSize()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(title, style = MaterialTheme.typography.headlineMedium)
            Text(
                "This is an early version of Quay for Samsung TVs. It can't play films and series yet.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = platform::closePlayer, modifier = Modifier.focusRequester(button)) { Text("Back") }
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
