package io.github.bierdav.quay

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Rational
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.bierdav.quay.PhonePlaybackActivity.Companion.aspect
import io.github.bierdav.quay.PhonePlaybackActivity.Companion.playbackSlot
import io.github.bierdav.quay.PhonePlaybackActivity.Companion.startPositionSeconds
import io.github.bierdav.quay.PhonePlaybackActivity.Companion.startsPaused
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.pairing.QuayTvPairingApi
import quay.ui.shared.restore.restorePlayback
import quay.ui.shared.screens.LocalLibraryConnect
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.tv.TvPlayerDockHost
import quay.ui.theme.QuayTheme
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
    private lateinit var player: TvPlayer
    private var pip by mutableStateOf(false)
    private var lastPipAspect: Rational? = null

    /** Whether the TV offers picture in picture at all; some (a Sony BRAVIA, say) don't, and keep only the dock. */
    private val supportsPip get() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        val app = application as QuayApplication
        val library = app.profileHost.libraryRepository
        player = TvPlayer(this, app).apply { onPlayerEvents = ::updatePip }
        pip = isInPictureInPictureMode
        // Recreated, it doesn't start again what the intent asked for once.
        val initialSlot = if (savedInstanceState == null) intent.playbackSlot() else null
        if (initialSlot != null) playFrom(intent)
        setContent {
            val state by app.phoneAuth.state.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            val homeViewModel: HomeViewModel = viewModel { HomeViewModel(library) }
            val auth = when (val current = state) {
                PhoneAuthState.Starting -> TvAuthState.Loading

                is PhoneAuthState.ChoosingProfile -> TvAuthState.ChoosingProfile(current.profiles, current.error)

                is PhoneAuthState.SignedOut -> TvAuthState.SignedOut(current.server, current.error, current.canGoBack)

                is PhoneAuthState.SignedIn -> {
                    val uiState = remember(current.server, current.store) {
                        app.uiState(current.server, current.store.profileId.value)
                    }
                    val session = remember(current.store, current.name) {
                        val platform = AndroidPlatformBridge(
                            context = this,
                            phoneAuth = app.phoneAuth,
                            profileId = current.store.profileId.value,
                            supportsDownloads = false,
                            playHere = { request ->
                                player.play(current, request)
                            },
                        )
                        TvSession(
                            current.name,
                            current.server,
                            current.store,
                            library,
                            platform,
                            connectAccess(),
                            onSwitchProfile = { scope.launch { app.phoneAuth.switchProfile() } },
                            uiState = uiState,
                        )
                    }
                    // An explicit launch for this profile takes precedence over the saved player.
                    LaunchedEffect(uiState) {
                        if (initialSlot?.profileId != current.store.profileId.value && player.playback == null) {
                            uiState.restorePlayback(current.store, session.platform)?.request?.let { request ->
                                if (player.playback == null) session.platform.play(request)
                            }
                        }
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
            TvPlayerDockHost(player.dock, player = { TvPlayerScreen() }, pip = pip) {
                val connectHost by app.connect.host.collectAsStateWithLifecycle()
                CompositionLocalProvider(LocalLibraryConnect provides connectHost?.connect) {
                    QuayTvApp(
                        auth = auth,
                        homeViewModel = homeViewModel,
                        signIn = signIn,
                        onSignOut = { scope.launch { app.phoneAuth.signOut() } },
                        dock = player.dock,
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
        }
    }

    /** The player, full screen or docked; in picture in picture and while docked it shows only the video. */
    @Composable
    private fun TvPlayerScreen() {
        val playback = player.playback ?: return
        QuayTheme {
            // Each title starts afresh: its own controls, credits and video.
            key(playback) {
                PhonePlayerScreen(
                    playback = playback,
                    pip = pip || !player.dock.full,
                    canUsePip = false,
                    close = player::close,
                    onBack = { if (playback.canEnterPip) player.dock.dock() else player.close() },
                    enterPip = {},
                    onVideoView = {},
                    keys = player.keys,
                    tv = true,
                    playNext = { next -> player.playNext(playback, next) },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        playFrom(intent)
    }

    /** Plays what [intent] asks for ([PLAY_FLAGS]), such as a title a phone started here, once its profile is open. */
    private fun playFrom(intent: Intent) {
        val slot = intent.playbackSlot() ?: return
        val app = application as QuayApplication
        lifecycleScope.launch {
            val state = app.phoneAuth.state.filterNot { it == PhoneAuthState.Starting }.first()
            val active = state as? PhoneAuthState.SignedIn ?: return@launch
            if (active.store.profileId.value != slot.profileId) return@launch
            player.play(
                active,
                PlaybackRequest(
                    titleId = slot.titleId,
                    episodeId = slot.episodeId,
                    videoId = slot.videoId,
                    trailer = slot.trailer,
                    title = intent.getStringExtra("title").orEmpty(),
                    subtitle = intent.getStringExtra("episodeTitle"),
                    startPositionSeconds = intent.startPositionSeconds(),
                    startPaused = intent.startsPaused(),
                ),
            )
        }
    }

    /**
     * The remote's media keys: full screen, the player takes them; docked, Play/Pause brings it back full screen
     * ([TvPlayerDockHost] does when the pages have focus, and this when nothing has). In picture in picture they go to
     * the media session.
     */
    // Activity.dispatchKeyEvent is public API; lint trips on the @RestrictTo
    // copy in androidx.core (a known false positive).
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = event.playerKey(tv = true)
        if (key == null || player.playback == null || pip) return super.dispatchKeyEvent(event)
        if (player.dock.full) {
            if (event.action == KeyEvent.ACTION_DOWN) player.keys.tryEmit(key)
            return true
        }
        if (super.dispatchKeyEvent(event)) return true
        val expands = event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
        if (expands && event.action == KeyEvent.ACTION_DOWN) player.dock.expand()
        return expands
    }

    override fun onStart() {
        super.onStart()
        player.onStart()
    }

    override fun onStop() {
        player.onStop(pip = isInPictureInPictureMode)
        super.onStop()
    }

    override fun onDestroy() {
        player.release(clearSavedPlayer = isFinishing)
        super.onDestroy()
    }

    /**
     * Home while a video plays (or buffers to), full screen or docked, takes it along in picture in picture where the
     * TV can; paused, ended or failed, it stays behind.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val playback = player.playback?.takeIf { it.canEnterPip } ?: return
        if (!supportsPip || isFinishing || isInPictureInPictureMode) return
        runCatching { enterPictureInPictureMode(pipParams(playback.player.videoSize.aspect())) }
    }

    override fun onPictureInPictureModeChanged(inPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPictureMode, newConfig)
        pip = inPictureInPictureMode
        // Back from picture in picture (from the launcher, or the TV's Full screen), the video fills the screen.
        if (!inPictureInPictureMode) player.dock.expand()
    }

    /** Keeps the picture in picture window to the video's shape as it plays there. */
    private fun updatePip() {
        if (!isInPictureInPictureMode) return
        val aspect = player.playback?.player?.videoSize?.aspect() ?: return
        if (aspect == lastPipAspect) return
        lastPipAspect = aspect
        runCatching { setPictureInPictureParams(pipParams(aspect)) }
    }

    private fun pipParams(aspect: Rational): PictureInPictureParams =
        PictureInPictureParams.Builder().setAspectRatio(aspect).build()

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

    internal companion object {
        /** How a title to play reaches the open TV app ([onNewIntent]) rather than a second one. */
        const val PLAY_FLAGS = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    }
}
