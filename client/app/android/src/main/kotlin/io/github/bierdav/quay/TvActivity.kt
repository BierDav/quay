package io.github.bierdav.quay

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import quay.ui.shared.home.HomeViewModel
import quay.ui.tv.QuayTvApp
import quay.ui.tv.TvAuthState
import quay.ui.tv.TvSession
import quay.ui.tv.TvSignIn

/**
 * The Android TV entry point. It shares [PhoneAuth], the profile database and the player with the phone app; on a
 * TV the server's sign-in page opens in a WebView and its `quay://auth` redirect finishes sign-in in place.
 */
class TvActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as QuayApplication
        val library = app.profileHost.libraryRepository
        setContent {
            val state by app.phoneAuth.state.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            var loginUrl by rememberSaveable { mutableStateOf<String?>(null) }
            val homeViewModel: HomeViewModel = viewModel { HomeViewModel(library) }
            val auth = when (val current = state) {
                PhoneAuthState.Starting -> TvAuthState.Loading

                is PhoneAuthState.SignedOut -> TvAuthState.SignedOut(current.server, current.error)

                is PhoneAuthState.SignedIn -> {
                    val session = remember(current.store, current.name) {
                        val platform =
                            AndroidPlatformBridge(this, app.phoneAuth, current.store.profileId.value, app.appScope)
                        TvSession(current.name, current.store, library, platform)
                    }
                    TvAuthState.SignedIn(session)
                }
            }
            val signIn = TvSignIn(
                loginUrl = loginUrl.takeIf { auth is TvAuthState.SignedOut },
                onStart = { server -> scope.launch { loginUrl = app.phoneAuth.startSignIn(server)?.toString() } },
                onCallback = { callback ->
                    loginUrl = null
                    app.appScope.launch { app.phoneAuth.finishSignIn(Uri.parse(callback)) }
                },
                onCancel = { loginUrl = null },
            )
            QuayTvApp(
                auth = auth,
                homeViewModel = homeViewModel,
                signIn = signIn,
                onSignOut = { scope.launch { app.phoneAuth.signOut() } },
            )
        }
    }
}
