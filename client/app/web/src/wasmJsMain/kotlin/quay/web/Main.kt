package quay.web

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeViewport
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import quay.data.di.ActiveProfileHost
import quay.data.sync.QuayConnectionFactory
import quay.ui.shared.QuayApp
import quay.ui.shared.QuaySession
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.screens.SharedLoadingScreen
import quay.ui.shared.screens.SharedSignInScreen
import quay.ui.theme.QuayTheme

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val profileHost = ActiveProfileHost(scope = hostScope)
    val auth = WebAuth(profileHost, QuayConnectionFactory(), server = pageOrigin())

    ComposeViewport {
        LaunchedEffect(auth) { auth.start() }
        QuayTheme {
            val authState by auth.state.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            val snackbarHostState = remember { SnackbarHostState() }
            Box(modifier = Modifier.fillMaxSize()) {
                when (val state = authState) {
                    WebAuthState.Starting -> SharedLoadingScreen()

                    is WebAuthState.SignedOut -> SharedSignInScreen(
                        server = auth.server,
                        error = state.error,
                        onSignIn = { auth.signIn() },
                        serverEditable = false,
                    )

                    is WebAuthState.SignedIn -> {
                        val viewModel = remember(profileHost) { HomeViewModel(profileHost.libraryRepository) }
                        val platform = remember(state.store) {
                            WebPlatformBridge(auth, state.store, hostScope) { message ->
                                snackbarHostState.showSnackbar(message)
                            }
                        }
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
                            applyTheme = false,
                        )
                    }
                }
                SnackbarHost(hostState = snackbarHostState, modifier = Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}
