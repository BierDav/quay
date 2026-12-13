package io.github.bierdav.quay

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import quay.ui.shared.QuayApp
import quay.ui.shared.home.HomeViewModel
import quay.ui.theme.QuayTheme

class MainActivity : ComponentActivity() {
    private val quayApp get() = application as QuayApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        receiveLogin(intent)
        setContent {
            val state by quayApp.phoneAuth.state.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            QuayTheme {
                when (val auth = state) {
                    PhoneAuthState.Starting -> SignInProgress()

                    is PhoneAuthState.SignedOut -> PhoneSignIn(auth) { server ->
                        val uri = quayApp.phoneAuth.startSignIn(server)
                        if (uri != null) {
                            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
                        }
                    }

                    is PhoneAuthState.SignedIn -> {
                        val home: HomeViewModel = viewModel { HomeViewModel(quayApp.profileHost.libraryRepository) }
                        QuayApp(
                            homeViewModel = home,
                            applyTheme = false,
                            titleContent = { titleId ->
                                PhoneTitleScreen(
                                    titleId,
                                    auth.store,
                                    quayApp.profileHost.libraryRepository,
                                    quayApp.phoneAuth,
                                )
                            },
                        ) {
                            PhoneAccount(auth, quayApp.phoneAuth) { scope.launch { quayApp.phoneAuth.signOut() } }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveLogin(intent)
    }

    private fun receiveLogin(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        val callback = intent.data ?: return
        quayApp.appScope.launch { quayApp.phoneAuth.finishSignIn(callback) }
    }
}
