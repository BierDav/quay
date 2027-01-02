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
import kotlinx.coroutines.launch
import quay.app.InstalledApp
import quay.ui.i18n.LocalizedQuayTheme
import quay.ui.shared.QuayApp
import quay.ui.shared.QuaySession
import quay.ui.shared.home.homeViewModel
import quay.ui.shared.restore.restorePlayback
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileGate
import quay.ui.shared.screens.SharedLoadingScreen
import quay.ui.shared.screens.SharedSignInScreen

class MainActivity : ComponentActivity() {
    private val quayApp get() = application as QuayApplication
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            val profiles by quayApp.phoneAuth.profiles.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            val profileActions = remember(scope) { quayApp.phoneAuth.actions(scope) }
            LocalizedQuayTheme(quayApp.languageSettings) {
                InstalledApp(inUse = quayApp.connect.playerOpen) {
                    when (val auth = state) {
                        PhoneAuthState.Starting -> SharedLoadingScreen()

                        is PhoneAuthState.ChoosingProfile ->
                            ProfileGate(DeviceProfiles(auth.profiles, profileActions), auth.error)

                        is PhoneAuthState.SignedOut -> SharedSignInScreen(
                            server = auth.server,
                            error = auth.error,
                            onSignIn = { server ->
                                quayApp.phoneAuth.startSignIn(server)?.let { uri ->
                                    val signIn = Intent(Intent.ACTION_VIEW, uri)
                                    startActivity(signIn.addCategory(Intent.CATEGORY_BROWSABLE))
                                }
                            },
                            onBack = if (auth.canGoBack) ({ scope.launch { quayApp.phoneAuth.back() } }) else null,
                        )

                        is PhoneAuthState.SignedIn -> {
                            val library = quayApp.profileHost.libraryRepository
                            val home = homeViewModel(library)
                            val session = QuaySession(
                                auth.name,
                                auth.server,
                                auth.store,
                                library,
                                auth.error,
                                DeviceProfiles(profiles, profileActions),
                            )
                            val platform = remember(auth.store) {
                                AndroidPlatformBridge(this, quayApp.phoneAuth, auth.store.profileId.value)
                            }
                            val uiState = remember(auth.server, auth.store) {
                                quayApp.uiState(auth.server, auth.store.profileId.value)
                            }
                            // The player open when Quay went down opens again, playing only after a quick restart. Once
                            // per process: if Android recreated the player itself, it took it first.
                            LaunchedEffect(uiState) {
                                uiState.restorePlayback(auth.store, platform)?.request?.let(platform::play)
                            }
                            val connect by quayApp.connect.host.collectAsStateWithLifecycle()
                            val cast = remember { PhoneCastTargets(this) }
                            QuayApp(
                                homeViewModel = home,
                                session = session,
                                platform = platform,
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
