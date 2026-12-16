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
import kotlinx.coroutines.launch
import quay.data.di.ActiveProfileHost
import quay.data.sync.QuayConnectionFactory
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalStorageLanguageStore
import quay.ui.i18n.LocalizedQuayTheme
import quay.ui.shared.QuayApp
import quay.ui.shared.QuaySession
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.screens.SharedLoadingScreen
import quay.ui.shared.screens.SharedSignInScreen

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val profileHost = ActiveProfileHost(scope = hostScope)
    val auth = WebAuth(profileHost, QuayConnectionFactory(), server = pageOrigin())
    val languageSettings = LanguageSettings(LocalStorageLanguageStore())
    val tvRemote = createTvRemote()

    ComposeViewport {
        LaunchedEffect(auth) { auth.start() }
        LocalizedQuayTheme(languageSettings) {
            if (tvRemote != null) {
                TvHost(tvRemote) { WebApp(auth, profileHost, hostScope, tv = true) }
            } else {
                WebApp(auth, profileHost, hostScope, tv = false)
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun WebApp(auth: WebAuth, profileHost: ActiveProfileHost, hostScope: CoroutineScope, tv: Boolean) {
    val authState by auth.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val playerWindow = remember { WebPlayerWindow() }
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

            is WebAuthState.SignedOut -> if (isTizenApp()) {
                // The TV app's web view shows only Quay: no identity provider's pages, which need a pointer.
                TvSignInUnavailable()
            } else {
                SharedSignInScreen(
                    server = auth.server,
                    error = state.error,
                    onSignIn = { auth.signIn() },
                    serverEditable = false,
                )
            }

            is WebAuthState.SignedIn -> {
                val viewModel = remember(profileHost) { HomeViewModel(profileHost.libraryRepository) }
                val platform = remember(state.store) { WebPlatformBridge(auth) }
                val connect = rememberWebConnect(platform, hostScope)
                val playing by platform.nowPlaying.collectAsStateWithLifecycle()
                val insets = if (tv) TvWindowInsets else WindowInsets.systemBars.union(WindowInsets.displayCutout)
                QuayApp(
                    homeViewModel = viewModel,
                    session = QuaySession(
                        name = state.name,
                        server = auth.server,
                        store = state.store,
                        library = profileHost.libraryRepository,
                        error = state.error,
                    ),
                    platform = platform,
                    onSignOut = { scope.launch { auth.signOut() } },
                    modifier = Modifier.hiddenUnderPlayer(tv && playing != null),
                    applyTheme = false,
                    // No traffic lights to clear: the same gap above the first item as below the last,
                    // as the desktop rail has in fullscreen.
                    railTopPadding = 19.5.dp,
                    windowInsets = insets,
                    connect = connect.host,
                )
                NowPlaying(platform, state.store, auth, hostScope, playerWindow, connect)
            }
        }
    }
}
