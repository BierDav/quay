package quay.web

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import quay.data.di.ActiveProfileHost
import quay.data.sync.QuayConnectionFactory
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalStorageLanguageStore
import quay.ui.i18n.LocalizedQuayTheme
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.pair_sign_in_first
import quay.ui.shared.QuayApp
import quay.ui.shared.QuaySession
import quay.ui.shared.home.homeViewModel
import quay.ui.shared.pairing.PairingApprovalDialog
import quay.ui.shared.pairing.QuayTvPairingApi
import quay.ui.shared.pairing.SharedTvSignInScreen
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.restorePlayback
import quay.ui.shared.restore.uiStateKey
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileGate
import quay.ui.shared.screens.SharedLoadingScreen
import quay.ui.shared.screens.SharedSignInScreen
import quay.ui.shared.tv.TvPlayerDockHost

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    val telemetry = webTelemetry()
    val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val profileHost = ActiveProfileHost(scope = hostScope)
    val auth = WebAuth(profileHost, QuayConnectionFactory(), server = pageOrigin())
    val languageSettings = LanguageSettings(LocalStorageLanguageStore())
    val tvRemote = createTvRemote()
    followUsage(tv = tvRemote != null)
    // The TV's pairing runs in the host's scope from poll to kept session, whatever the sign-in screen does.
    val tvPairing = TvPairingRunner(hostScope)

    ComposeViewport {
        LaunchedEffect(auth) { auth.start() }
        LaunchedEffect(auth) { auth.keepAvatars() }
        LaunchedEffect(auth) { telemetry.follow(auth.state.map { it.account(auth.server) }, auth.server) }
        LocalizedQuayTheme(languageSettings) {
            if (tvRemote != null) {
                TvHost(tvRemote) {
                    WebApp(
                        auth,
                        profileHost,
                        hostScope,
                        tv = true,
                        tvPairing = tvPairing,
                        openExternal = rememberTvExternalOpener(),
                    )
                }
            } else {
                WebApp(auth, profileHost, hostScope, tv = false)
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun WebApp(
    auth: WebAuth,
    profileHost: ActiveProfileHost,
    hostScope: CoroutineScope,
    tv: Boolean,
    tvPairing: TvPairingRunner? = null,
    openExternal: ((String) -> Unit)? = null,
) {
    val authState by auth.state.collectAsStateWithLifecycle()
    val profiles by auth.profiles.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val profileActions = remember(scope) { auth.actions(scope) }
    val playerWindow = remember { WebPlayerWindow() }
    val uiStateStorage = remember { LocalStorageUiStateStorage() }
    LaunchedEffect(tv) { if (!tv) initializePlayerHistory() }
    Box(
        modifier = Modifier.fillMaxSize()
            // The player follows the mouse anywhere on the page; touches reveal it by tapping.
            .onPointerEvent(PointerEventType.Move) { event ->
                if (event.changes.first().type == PointerType.Mouse) playerWindow.pointerMoved()
            }
            .onPointerEvent(PointerEventType.Exit) { event ->
                if (event.changes.first().type == PointerType.Mouse) playerWindow.pointerLeft()
            },
    ) {
        when (val state = authState) {
            WebAuthState.Starting -> SharedLoadingScreen()

            is WebAuthState.ChoosingProfile -> ProfileGate(DeviceProfiles(state.profiles, profileActions), state.error)

            is WebAuthState.SignedOut -> if (tv && tvPairing != null) {
                WebTvSignIn(auth, state, tvPairing, openExternal)
            } else {
                // Opened from a TV's QR code while signed out: the code waits in the tab through the sign-in
                // redirect, and the approval question follows once signed in.
                val pairCode by auth.pairCode.collectAsStateWithLifecycle()
                SharedSignInScreen(
                    server = auth.server,
                    error = state.error,
                    onSignIn = { auth.signIn() },
                    serverEditable = false,
                    notice = pairCode?.takeIf {
                        it.isNotBlank()
                    }?.let { quayString(Res.string.pair_sign_in_first, it) },
                    onBack = if (state.canGoBack) ({ scope.launch { auth.back() } }) else null,
                )
            }

            is WebAuthState.SignedIn -> {
                val viewModel = homeViewModel(profileHost.libraryRepository)
                val platform = remember(state.store) { WebPlatformBridge(auth, state.store.profileId.value) }
                val uiState = remember(state.store) {
                    UiStateKeeper(uiStateStorage, uiStateKey(auth.server, state.store.profileId.value))
                }
                SaveUiStateOnPageHide(uiState)
                // The player open when the page went away opens again, playing only after a quick reload.
                LaunchedEffect(uiState) { uiState.restorePlayback(state.store, platform)?.request?.let(platform::play) }
                val connect = rememberWebConnect(platform, hostScope, tv)
                val insets = if (tv) TvWindowInsets else WindowInsets.systemBars.union(WindowInsets.displayCutout)
                TvPlayerDockHost(
                    dock = platform.playerDock,
                    player = { NowPlaying(platform, state.store, auth, hostScope, playerWindow, connect, uiState) },
                ) {
                    QuayApp(
                        homeViewModel = viewModel,
                        session = QuaySession(
                            name = state.name,
                            server = auth.server,
                            store = state.store,
                            library = profileHost.libraryRepository,
                            error = state.error,
                            profiles = DeviceProfiles(profiles, profileActions),
                        ),
                        platform = platform,
                        applyTheme = false,
                        // No traffic lights to clear: the same gap above the first item as below the last,
                        // as the desktop rail has in fullscreen.
                        railTopPadding = 19.5.dp,
                        windowInsets = insets,
                        connect = connect.host,
                        cast = connect.cast,
                        uiState = uiState,
                    )
                }
                val pairCode by auth.pairCode.collectAsStateWithLifecycle()
                pairCode?.let { code ->
                    PairingApprovalDialog(platform, state.name, code, onDismiss = auth::dismissPairing)
                }
            }
        }
    }
}

/**
 * Signing in on a TV: a code and QR code to approve from a phone or computer, polled until someone does; the
 * identity provider's page on the TV stays a button away. The pairing itself runs in [tvPairing], so this screen
 * going away as the TV signs in can't lose an approval the server already handed out.
 */
@Composable
private fun WebTvSignIn(
    auth: WebAuth,
    signedOut: WebAuthState.SignedOut,
    tvPairing: TvPairingRunner,
    openExternal: ((String) -> Unit)?,
) {
    val pairing = remember(auth, tvPairing) {
        tvPairing.pair(auth.server, { QuayTvPairingApi(auth.server, tvDeviceName()) }) { _, session ->
            auth.signInPaired(session)
        }
    }
    val state by pairing.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val inAppSignIn = remember { tvInAppSignIn() }
    SharedTvSignInScreen(
        state,
        signedOut.error,
        onSignInHere = if (inAppSignIn) ({ scope.launch { auth.signIn() } }) else null,
        onOpenPairPage = openExternal,
        onBack = if (signedOut.canGoBack) ({ scope.launch { auth.back() } }) else null,
    )
}
