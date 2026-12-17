package io.github.bierdav.quay

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.pairing.QuayTvPairingApi
import quay.ui.shared.screens.ProfileChoice
import quay.ui.tv.QuayTvApp
import quay.ui.tv.TvAuthState
import quay.ui.tv.TvConnectAccess
import quay.ui.tv.TvProfiles
import quay.ui.tv.TvSession
import quay.ui.tv.TvSignIn

/**
 * The Android TV entry point. It shares [PhoneAuth], the profile database and the player with the phone app; on a
 * TV the server's sign-in page opens in [TvLoginActivity].
 */
class TvActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as QuayApplication
        val library = app.profileHost.libraryRepository
        setContent {
            val state by app.phoneAuth.state.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            val homeViewModel: HomeViewModel = viewModel { HomeViewModel(library) }
            val auth = when (val current = state) {
                PhoneAuthState.Starting -> TvAuthState.Loading

                is PhoneAuthState.ChoosingProfile -> TvAuthState.ChoosingProfile(current.profiles, current.error)

                is PhoneAuthState.SignedOut -> TvAuthState.SignedOut(current.server, current.error, current.canGoBack)

                is PhoneAuthState.SignedIn -> {
                    val session = remember(current.store, current.name) {
                        val platform = AndroidPlatformBridge(
                            context = this,
                            phoneAuth = app.phoneAuth,
                            profileId = current.store.profileId.value,
                            supportsDownloads = false,
                        )
                        TvSession(
                            current.name,
                            current.server,
                            current.store,
                            library,
                            platform,
                            connectAccess(),
                            onSwitchProfile = { scope.launch { app.phoneAuth.switchProfile() } },
                        )
                    }
                    TvAuthState.SignedIn(session)
                }
            }
            val signIn = remember(scope) {
                object : TvSignIn {
                    override fun start(server: String) {
                        scope.launch {
                            app.phoneAuth.startSignIn(server)?.let {
                                startActivity(TvLoginActivity.intent(this@TvActivity, it))
                            }
                        }
                    }

                    override fun useServer(server: String) {
                        scope.launch { app.phoneAuth.useServer(server) }
                    }

                    override fun pairing(server: String) = app.phoneAuth.serverOrigin(server)?.let { origin ->
                        app.tvPairing.pair(origin, { QuayTvPairingApi(origin, tvName()) }) { approvedOn, session ->
                            app.phoneAuth.signInPaired(approvedOn, session)
                        }
                    }
                }
            }
            QuayTvApp(
                auth = auth,
                homeViewModel = homeViewModel,
                signIn = signIn,
                onSignOut = { scope.launch { app.phoneAuth.signOut() } },
                profiles = remember(scope) {
                    object : TvProfiles {
                        override fun pick(profile: ProfileChoice) {
                            scope.launch { app.phoneAuth.choose(profile) }
                        }

                        override fun add() {
                            scope.launch { app.phoneAuth.addProfile() }
                        }

                        override fun back() {
                            scope.launch { app.phoneAuth.back() }
                        }

                        override fun switch() {
                            scope.launch { app.phoneAuth.switchProfile() }
                        }
                    }
                },
            )
        }
    }

    /** What the phone that signs this TV in calls it: its maker and model, as Android TV's settings do. */
    private fun tvName(): String = listOf(Build.MANUFACTURER.replaceFirstChar { it.uppercase() }, Build.MODEL)
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(" ")
        .ifBlank { "Android TV" }

    /** "Display over other apps" lets a phone's Play open the player while Quay is in the background. */
    private fun connectAccess() = TvConnectAccess(
        isAllowed = { Settings.canDrawOverlays(this) },
        allow = {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                )
            }
        },
    )
}
