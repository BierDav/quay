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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import quay.ui.i18n.LocalizedQuayTheme
import quay.ui.shared.QuayApp
import quay.ui.shared.QuaySession
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.screens.SharedLoadingScreen
import quay.ui.shared.screens.SharedSignInScreen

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
            LocalizedQuayTheme(quayApp.languageSettings) {
                when (val auth = state) {
                    PhoneAuthState.Starting -> SharedLoadingScreen()

                    is PhoneAuthState.SignedOut -> SharedSignInScreen(
                        server = auth.server,
                        error = auth.error,
                        onSignIn = { server ->
                            quayApp.phoneAuth.startSignIn(server)?.let { uri ->
                                startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
                            }
                        },
                    )

                    is PhoneAuthState.SignedIn -> {
                        val library = quayApp.profileHost.libraryRepository
                        val home: HomeViewModel = viewModel { HomeViewModel(library) }
                        val session = QuaySession(auth.name, auth.server, auth.store, library, auth.error)
                        val platform = remember(auth.store) {
                            AndroidPlatformBridge(this, quayApp.phoneAuth, auth.store.profileId.value, quayApp.appScope)
                        }
                        val connect by quayApp.connect.host.collectAsStateWithLifecycle()
                        QuayApp(
                            homeViewModel = home,
                            session = session,
                            platform = platform,
                            onSignOut = { scope.launch { quayApp.phoneAuth.signOut() } },
                            applyTheme = false,
                            rightRailInLandscape = true,
                            connect = connect,
                        )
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
