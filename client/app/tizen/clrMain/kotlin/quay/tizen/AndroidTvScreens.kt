package quay.tizen

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import quay.tizen.auth.TizenAuth
import quay.tizen.auth.TizenAuthState
import quay.ui.resources.Res
import quay.ui.resources.tizen_sign_in_body
import quay.ui.shared.home.homeViewModel
import quay.ui.shared.pairing.TvPairing
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.UiStateStorage
import quay.ui.shared.restore.uiStateKey
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.LocalLibraryConnect
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.tv.TvOwnPages
import quay.ui.shared.tv.TvPlayerDock
import quay.ui.shared.tv.TvPlayerDockHost
import quay.ui.tv.QuayTvApp
import quay.ui.tv.TvAuthState
import quay.ui.tv.TvProfiles
import quay.ui.tv.TvSession
import quay.ui.tv.TvSignIn

/** Android TV's own screens (ui/tv) for the whole app: what TvActivity in app/android is there. */
@Composable
internal fun AndroidTvScreens(
    tizen: QuayTizenRemote,
    auth: TizenAuth,
    state: TizenAuthState,
    uiStates: UiStateStorage,
    pairings: TvPairingRunner,
    actions: ProfileActions,
    scope: CoroutineScope,
) {
    val home = homeViewModel(remember(auth, scope) { ReportingLibrary(auth.library, scope) })
    val profiles = remember(auth, actions, scope) {
        object : TvProfiles, ProfileActions by actions {
            override fun back() {
                scope.launch { auth.back() }
            }
        }
    }
    val signIn = remember(auth, pairings, scope) { TizenTvSignIn(tizen, auth, pairings, scope) }

    @Composable
    fun App(shown: TvAuthState, dock: TvPlayerDock?) = TvOwnPages(Modifier.fillMaxSize()) {
        QuayTvApp(auth = shown, homeViewModel = home, signIn = signIn, profiles = profiles, dock = dock)
    }
    when (state) {
        TizenAuthState.Starting -> App(TvAuthState.Loading, null)
        is TizenAuthState.ChoosingProfile -> App(TvAuthState.ChoosingProfile(state.profiles, state.error), null)
        is TizenAuthState.SignedOut -> {
            // The remote's Back too, not only the screen's button: at the app's root it would leave.
            val back = rememberNavigationEventState(NavigationEventInfo.None)
            NavigationBackHandler(back, isBackEnabled = state.canGoBack, onBackCompleted = profiles::back)
            App(TvAuthState.SignedOut(state.server, state.error, state.canGoBack), null)
        }
        is TizenAuthState.SignedIn -> {
            val choices by auth.profiles.collectAsStateWithLifecycle()
            val platform = remember(state.store) {
                TizenPlatformBridge(auth, state.store.profileId.value) { tizen.uriHandler.openUri(it) }
            }
            val uiState = remember(state.store) { UiStateKeeper(uiStates, uiStateKey(state.server, state.store.profileId.value)) }
            val player = rememberTvConnect(auth, platform, state.store, uiState)
            val session = TvSession(
                name = state.name,
                server = state.server,
                store = state.store,
                library = auth.library,
                platform = platform,
                profiles = DeviceProfiles(choices, profiles),
                error = state.error,
                uiState = uiState,
            )
            TvPlayerDockHost(dock = platform.playerDock, player = { NowPlaying(platform, state.store, scope, uiState, player) }) {
                CompositionLocalProvider(LocalLibraryConnect provides player.connect) {
                    App(TvAuthState.SignedIn(session), platform.playerDock)
                }
            }
        }
    }
}

/** Signing in on [auth]: another device approves the TV's code, or the TV's own browser opens the page that does. */
private class TizenTvSignIn(
    private val tizen: QuayTizenRemote,
    private val auth: TizenAuth,
    private val pairings: TvPairingRunner,
    private val scope: CoroutineScope,
) : TvSignIn {
    override val instructions get() = Res.string.tizen_sign_in_body

    /** The page belongs to a code, so another [server] first has to show one. */
    override fun start(server: String) {
        val page = pairing(server)?.state?.value?.verificationUrl
        if (page == null) useServer(server) else tizen.uriHandler.openUri(page)
    }

    override fun useServer(server: String) {
        scope.launch { auth.useServer(server) }
    }

    override fun pairing(server: String): TvPairing? {
        val signedOut = auth.state.value as? TizenAuthState.SignedOut ?: return null
        val inUse = signedOut.server.takeIf { it == server.trim().trimEnd('/') && !signedOut.askServer } ?: return null
        return auth.pair(pairings, inUse)
    }
}
