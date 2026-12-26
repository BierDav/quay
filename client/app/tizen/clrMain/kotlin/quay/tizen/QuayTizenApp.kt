package quay.tizen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import quay.tizen.auth.TizenAuth
import quay.tizen.auth.TizenAuthState
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalTvTranslations
import quay.ui.i18n.LocalizedQuayTheme
import quay.ui.i18n.TvTranslations
import quay.ui.shared.IoDispatcher
import quay.ui.shared.QuayApp
import quay.ui.shared.QuaySession
import quay.ui.shared.home.homeViewModel
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.UiStateStorage
import quay.ui.shared.restore.uiStateKey
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileGate
import quay.ui.shared.screens.SharedLoadingScreen
import quay.ui.shared.tv.TV_WIDTH_DP
import quay.ui.shared.tv.TvPlayerDockHost

/**
 * The root the Tizen host composes into its window: signing in, picking a profile, and Quay's pages. [scope] outlives the
 * screens and runs off the thread that draws, which must not wait for files or the network.
 *
 * @param language the language chosen on this TV, and [translations] what the texts are in it
 * @param onPages hears whose pages show, before they are drawn; null for the screens that sign in
 * @param androidTvScreens shows Android TV's own screens (ui/tv) instead of the shared ones in TV mode. The build decides
 * (`-p:QuayTvScreens`); the tests have both.
 */
@Composable
fun QuayTizenApp(
    tizen: QuayTizenRemote,
    auth: TizenAuth,
    uiStates: UiStateStorage,
    scope: CoroutineScope,
    language: LanguageSettings,
    translations: TvTranslations,
    onPages: (profile: String?) -> Unit = {},
    androidTvScreens: Boolean = ANDROID_TV_SCREENS,
) {
    remember { followSceneWithMain() } // before anything asks for Dispatchers.Main
    val pairings = remember(scope) { TvPairingRunner(scope) }
    val profileActions = remember(auth, scope) { auth.actions(scope) }
    LaunchedEffect(auth) { withContext(IoDispatcher) { auth.start() } }
    LaunchedEffect(auth) { withContext(IoDispatcher) { auth.keepAvatars() } }
    val authState by auth.state.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalTvTranslations provides translations) {
        LocalizedQuayTheme(language) {
            TvHost(tizen, if (androidTvScreens) ANDROID_TV_WIDTH_DP else TV_WIDTH_DP) {
                TellWhosePages((authState as? TizenAuthState.SignedIn)?.store?.profileId?.value, onPages)
                if (androidTvScreens) {
                    AndroidTvScreens(tizen, auth, authState, uiStates, pairings, profileActions, scope)
                    return@TvHost
                }
                // Signing in has two pages, and the one with the address disables all it has while it saves: that loses the focus.
                FocusEachScreen(authState as? TizenAuthState.SignedOut ?: authState::class)
                when (val state = authState) {
                    TizenAuthState.Starting -> SharedLoadingScreen()
                    is TizenAuthState.ChoosingProfile -> ProfileGate(DeviceProfiles(state.profiles, profileActions), state.error)
                    is TizenAuthState.SignedOut ->
                        TizenSignIn(auth, state, pairings, scope, openInBrowser = { tizen.uriHandler.openUri(it) })

                    is TizenAuthState.SignedIn -> Pages(tizen, auth, state, uiStates, profileActions, scope)
                }
            }
        }
    }
}

/** Tells [onPages] while the pages of [profile] show. It runs with the change of the screen, in the frame that draws them first, or no longer. */
@Composable
private fun TellWhosePages(profile: String?, onPages: (String?) -> Unit) {
    if (profile == null) return
    DisposableEffect(profile) {
        onPages(profile)
        onDispose { onPages(null) }
    }
}

/** Quay's pages for the profile that is open, as WebApp in app/web's `Main.kt`. */
@Composable
private fun Pages(
    tizen: QuayTizenRemote,
    auth: TizenAuth,
    state: TizenAuthState.SignedIn,
    uiStates: UiStateStorage,
    actions: ProfileActions,
    scope: CoroutineScope,
) {
    val profiles by auth.profiles.collectAsStateWithLifecycle()
    val platform = remember(state.store) {
        TizenPlatformBridge(auth, state.store.profileId.value) { tizen.uriHandler.openUri(it) }
    }
    val home = homeViewModel(remember(auth, scope) { ReportingLibrary(auth.library, scope) })
    val uiState = remember(state.store) { UiStateKeeper(uiStates, uiStateKey(state.server, state.store.profileId.value)) }
    val player = rememberTvConnect(auth, platform, state.store, uiState)
    TvPlayerDockHost(dock = platform.playerDock, player = { NowPlaying(platform, state.store, scope, uiState, player) }) {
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
            connect = player.host,
            applyTheme = false,
            // The same gap above the rail's first item as below the last, as in the browser.
            railTopPadding = 19.5.dp,
            windowInsets = TvWindowInsets,
            uiState = uiState,
        )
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
