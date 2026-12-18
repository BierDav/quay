package io.github.bierdav.quay

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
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
import quay.ui.shared.restore.restorePlayback
import quay.ui.shared.screens.SharedLoadingScreen
import quay.ui.shared.screens.SharedProfilePickerScreen
import quay.ui.shared.screens.SharedSignInScreen

class MainActivity : ComponentActivity() {
    private val quayApp get() = application as QuayApplication
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Recreated by Android (after it reclaimed the app in the background, say), the player comes back on its own.
        val freshStart = savedInstanceState == null
        enableEdgeToEdge()
        // Draw into the camera cutout on every edge: pages run under it in landscape while the rail and content
        // keep clear through the safe area. enableEdgeToEdge sets this too; it is spelled out so it stays.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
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

                    is PhoneAuthState.ChoosingProfile -> SharedProfilePickerScreen(
                        profiles = auth.profiles,
                        error = auth.error,
                        onPick = { profile -> scope.launch { quayApp.phoneAuth.choose(profile) } },
                        onAdd = { scope.launch { quayApp.phoneAuth.addProfile() } },
                    )

                    is PhoneAuthState.SignedOut -> SharedSignInScreen(
                        server = auth.server,
                        error = auth.error,
                        onSignIn = { server ->
                            quayApp.phoneAuth.startSignIn(server)?.let { uri ->
                                startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
                            }
                        },
                        onBack = if (auth.canGoBack) ({ scope.launch { quayApp.phoneAuth.back() } }) else null,
                    )

                    is PhoneAuthState.SignedIn -> {
                        val library = quayApp.profileHost.libraryRepository
                        val home: HomeViewModel = viewModel { HomeViewModel(library) }
                        val session = QuaySession(
                            auth.name,
                            auth.server,
                            auth.store,
                            library,
                            auth.error,
                            onSwitchProfile = { scope.launch { quayApp.phoneAuth.switchProfile() } },
                        )
                        val platform = remember(auth.store) {
                            AndroidPlatformBridge(this, quayApp.phoneAuth, auth.store.profileId.value)
                        }
                        val uiState = remember(auth.store) { quayApp.uiState(auth.store.profileId.value) }
                        // The player open when Quay quit opens again, playing only after a quick restart.
                        LaunchedEffect(uiState) {
                            if (freshStart) uiState.restorePlayback(auth.store)?.let(platform::play)
                        }
                        val connect by quayApp.connect.host.collectAsStateWithLifecycle()
                        val cast = remember { PhoneCastTargets(this) }
                        QuayApp(
                            homeViewModel = home,
                            session = session,
                            platform = platform,
                            onSignOut = { scope.launch { quayApp.phoneAuth.signOut() } },
                            applyTheme = false,
                            connect = connect,
                            cast = cast,
                            uiState = uiState,
                        )
                    }
                }
            }
        }
    }

    override fun onStop() {
        quayApp.saveUiState()
        super.onStop()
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
