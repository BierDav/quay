package io.github.bierdav.quay

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import quay.ui.shared.QuayApp
import quay.ui.shared.home.HomeViewModel
import quay.ui.theme.QuayTheme

class MainActivity : ComponentActivity() {
    private val quayApp get() = application as QuayApplication
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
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
                            rightRailInLandscape = true,
                            homeContent = { homeState, openTitle ->
                                PhoneHomeScreen(homeState, auth.store, quayApp.phoneAuth, onSelectTitle = openTitle)
                            },
                            titleContent = { titleId, summary, openTitle, back ->
                                PhoneTitleScreen(
                                    titleId = titleId,
                                    store = auth.store,
                                    library = quayApp.profileHost.libraryRepository,
                                    phoneAuth = quayApp.phoneAuth,
                                    summary = summary,
                                    onOpenTitle = openTitle,
                                    onBack = back,
                                )
                            },
                            searchContent = { openTitle ->
                                PhoneSearchScreen(quayApp.phoneAuth, onOpenTitle = openTitle)
                            },
                            downloadsContent = { openTitle ->
                                PhoneDownloadsScreen(auth.store, onOpenTitle = openTitle)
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
