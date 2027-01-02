package io.github.bierdav.quay

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.PictureInPictureUiState
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Rational
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.restore.RestoredPlayback
import quay.ui.shared.restore.SavedPlayer
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.restorePlayback
import quay.ui.theme.QuayTheme
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal data class PlaybackSlot(
    val profileId: String,
    val titleId: String,
    val episodeId: String?,
    val videoId: String,
    /** [videoId] is a YouTube trailer, streamed straight from YouTube. */
    val trailer: Boolean = false,
)

@OptIn(UnstableApi::class)
class PhonePlaybackActivity : ComponentActivity() {
    private var playback by mutableStateOf<PhonePlayback?>(null)
    private var mediaSession: MediaSession? = null
    private var videoView: View? = null
    private var lastPipParams: PipParams? = null
    private var pip by mutableStateOf(false)
    private var pipTransition by mutableStateOf(false)
    private var windowStarted = false

    /** When this activity opened, for how long its video took to start. */
    private var openedAt: TimeMark = TimeSource.Monotonic.markNow()

    /** Where this profile's app stands, so a restart reopens the player; set once the player is set up. */
    private var uiState: UiStateKeeper? = null
    private val playerKeys = MutableSharedFlow<PlayerKey>(extraBufferCapacity = 16)
    private val videoLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        // Android can lay out the fullscreen destination before reporting that PiP has ended.
        updatePip(fromVideoLayout = true)
    }
    private val supportsPip get() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    /** A TV, whose remote moves through the player's controls instead of acting on the video at once. */
    private val tv get() = (application as QuayApplication).connect.isTv
    private val tellsPauses get() = sessionTellsPauses(tv)

    override fun onCreate(savedInstanceState: Bundle?) {
        openedAt = TimeSource.Monotonic.markNow()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        volumeControlStream = AudioManager.STREAM_MUSIC
        pip = isInPictureInPictureMode
        val slot = intent.playbackSlot()
        if (slot == null) {
            finish()
            return
        }
        val app = application as QuayApplication
        // Recreated with no player before it in this process: Android ended the app in the background and brings the
        // player back from its first intent, which may name an episode played before the one that was open.
        val afterProcessDeath = savedInstanceState != null && !playerOpenedInProcess
        playerOpenedInProcess = true
        lifecycleScope.launch {
            val state = app.phoneAuth.state.filterNot { it == PhoneAuthState.Starting }.first()
            val active = state as? PhoneAuthState.SignedIn
            if (active == null || active.store.profileId.value != slot.profileId) {
                finish()
                return@launch
            }
            val keeper = app.uiState(active.server, slot.profileId)
            uiState = keeper
            // Taken in any case, so the app doesn't open it a second time: once per process, whoever asks first.
            val platform = AndroidPlatformBridge(this@PhonePlaybackActivity, app.phoneAuth, slot.profileId)
            val restored = if (afterProcessDeath) keeper.restorePlayback(active.store, platform) else null
            keeper.takeRestoredPlayback()
            setup(app, active, slot, restored, afterProcessDeath)
            app.phoneAuth.state.collect { auth ->
                if ((auth as? PhoneAuthState.SignedIn)?.store !== active.store) finish()
            }
        }
    }

    /**
     * Opens the player. After process death it opens what the app saved last ([restored], checked to be still
     * there), whatever episode the first intent named, and plays only if it went down playing moments ago; with
     * nothing saved to vouch for it, the intent's video opens paused.
     */
    private fun setup(
        app: QuayApplication,
        active: PhoneAuthState.SignedIn,
        intentSlot: PlaybackSlot,
        restored: RestoredPlayback?,
        afterProcessDeath: Boolean,
    ) {
        val keeper = uiState ?: return
        val open = opening(intentSlot, restored, afterProcessDeath)
        if (intent.getBooleanExtra(EXTRA_REPLACES_OPEN, false)) app.connect.closeOpenPlayer()
        if (restored != null) intent = intent(this, open.slot, open.title, open.episode, open.start, open.paused)
        val session = PhonePlayback(
            app,
            active.store,
            open.slot,
            open.title,
            open.episode,
            lifecycleScope,
            open.start,
            startPaused = open.paused,
            askedAt = openedAt,
        )
        playback = session
        app.connect.bind(session, ::finish, ::inView)
        lifecycleScope.launch {
            while (true) {
                playback?.let(app.connect::report)
                // Where it stands, every few seconds; play and pause are saved as they happen ([watch]). In the
                // background it was paused on the way there ([onStop]), which a restart shouldn't undo, unless it
                // plays on as sound with the screen off.
                if (inSight()) playback?.savedPlayer()?.let(keeper::updatePlayer)
                delay(CONNECT_REPORT_MS)
            }
        }
        // The session drives the media notification (PlaybackService), the lock screen, media buttons and
        // Bluetooth controls; it wraps the Cast-aware player, so they control a Cast device while casting. Other apps
        // read from it whether the viewer paused: held while another app has the sound for a moment, playback goes on
        // by itself, so there the session says it plays, at speed 0, and a media key then does pause it. A TV's own
        // home screen reads it instead, and has always been told that it pauses.
        val ms = MediaSession.Builder(this, session.player)
            .setShowPlayButtonIfPlaybackIsSuppressed(!tellsPauses)
            // Unique, so a player opened over another one doesn't clash with the session it hasn't released yet.
            .setId("quay-playback-${SystemClock.elapsedRealtimeNanos()}")
            .setSessionActivity(
                PendingIntent.getActivity(
                    this,
                    0,
                    bringIntent(this),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setMediaButtonPreferences(seekButtons())
            .setCallback(PlaybackSessionCallback)
            .build()
        mediaSession = ms
        watch(app, session)
        // Follows the shared status rather than player events: a stream that fails to open never reaches the player.
        lifecycleScope.launch {
            snapshotFlow { playback?.status?.controllable == true }.distinctUntilChanged().collect { controllable ->
                if (isFinishing) return@collect
                if (controllable) PlaybackService.show(this@PhonePlaybackActivity, ms) else PlaybackService.hide(ms)
            }
        }
        keepScreenOnWhilePlaying { playback }
        setContent {
            QuayTheme {
                playback?.let { current ->
                    PhonePlayerScreen(
                        playback = current,
                        pip = pip || pipTransition,
                        canUsePip = supportsPip,
                        close = ::finish,
                        enterPip = { enterPip() },
                        onVideoView = ::setVideoView,
                        keys = playerKeys,
                        tv = tv,
                        playNext = if (tv) null else { next -> playNext(app, active, next) },
                    )
                }
            }
        }
        session.load()
    }

    /** What the player opens: the video, its names, where it starts and whether it starts paused. */
    private class Opening(
        val slot: PlaybackSlot,
        val title: String,
        val episode: String?,
        val start: Double?,
        val paused: Boolean,
    )

    /** [restored] if there is one, else what the intent names; see [setup]. */
    private fun opening(intentSlot: PlaybackSlot, restored: RestoredPlayback?, afterProcessDeath: Boolean): Opening {
        val saved = restored?.player
        if (restored != null && saved != null) {
            return Opening(
                slot = intentSlot.copy(
                    titleId = saved.titleId,
                    episodeId = saved.episodeId,
                    videoId = saved.videoId,
                    trailer = false,
                ),
                title = saved.title,
                episode = saved.subtitle,
                start = saved.positionMs / 1_000.0,
                paused = !restored.autoplay,
            )
        }
        return Opening(
            slot = intentSlot,
            title = intent.getStringExtra("title").orEmpty(),
            episode = intent.getStringExtra("episodeTitle"),
            start = intent.getDoubleExtra(EXTRA_START, -1.0).takeIf { it >= 0 },
            paused = afterProcessDeath || intent.startsPaused(),
        )
    }

    /**
     * Keeps the picture in picture window and Connect up to date with [session]'s player, and the saved player with
     * each play and pause as it happens, so a kill right after one restores it as it was.
     */
    private fun watch(app: QuayApplication, session: PhonePlayback) {
        session.player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (playback !== session) return
                updatePip()
                app.connect.report(session)
                // In the background it was paused on the way there ([onStop]), which a restart shouldn't undo.
                if (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) && inSight()) {
                    session.savedPlayer()?.let { uiState?.updatePlayer(it) }
                }
            }
        })
    }

    /** Whether the player is on screen or in picture in picture. */
    private fun inView() = windowStarted || isInPictureInPictureMode

    /** Whether the player is [inView], or plays on as sound with the screen off. */
    private fun inSight() = inView() || playback?.soundOnly == true

    /**
     * Moves on to [next], the following episode, in this window: a new session takes over the player the current
     * one loaded ahead for it, so it starts at once, and the notification, the lock screen and Connect follow along.
     * The current session saves where it ended and closes.
     */
    private fun playNext(app: QuayApplication, active: PhoneAuthState.SignedIn, next: PlaybackRequest): Boolean {
        val current = playback ?: return false
        val episodeId = next.episodeId ?: return false
        current.finish()
        val slot = current.slot.copy(titleId = next.titleId, episodeId = episodeId, videoId = next.videoId)
        val session = PhonePlayback(
            app,
            active.store,
            slot,
            next.title,
            next.subtitle,
            lifecycleScope,
            handedOver = current.takePreload(next.videoId),
        )
        app.connect.unbind(current)
        playback = session
        app.connect.bind(session, ::finish, ::inView)
        watch(app, session)
        // Loaded first, so the session goes from one playing player to the next, with no pause to be seen between.
        if (tellsPauses) session.load()
        mediaSession?.player = session.player
        // Opened again (after Android reclaimed the window, say), it shows this episode.
        intent = intent(this, slot, next.title, next.subtitle)
        current.close()
        if (!tellsPauses) session.load()
        return true
    }

    // Activity.dispatchKeyEvent is public API; lint trips on the @RestrictTo
    // copy in androidx.core (a known false positive).
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = event.playerKey(tv)
        if (key == null || playback == null || pip) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) playerKeys.tryEmit(key)
        return true
    }

    /** The open player, brought to the front to play on ([resumeIntent]) or as it is (its notification). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_RESUME, false)) playback?.play()
    }

    override fun onStart() {
        super.onStart()
        windowStarted = true
        // The service may have been refused while the player was in the background; in front, it can start.
        val ms = mediaSession
        if (ms != null && playback?.status?.controllable == true) PlaybackService.show(this, ms)
        playback?.playSoundOnly(false)
    }

    override fun onResume() {
        super.onResume()
        if (!isInPictureInPictureMode) {
            pipTransition = false
            hideSystemBars()
        }
    }

    override fun finish() {
        if (tellsPauses) endSession()
        super.finish()
    }

    /**
     * Ends the media session, before a closing player pauses: whoever follows it, such as an assistant that waits for
     * the viewer to pause, sees the session go rather than a pause that wasn't one.
     */
    private fun endSession() {
        mediaSession?.let {
            PlaybackService.hide(it)
            it.release()
        }
        mediaSession = null
    }

    override fun onStop() {
        windowStarted = false
        // Closed by Android for the viewer, from picture in picture or the list of recent apps.
        if (isFinishing && tellsPauses) endSession()
        // Whether it played up to here, before the pause below: a restart moments from now plays on. The app notes
        // that it went down once its last activity stops (QuayApplication).
        playback?.savedPlayer()?.let { uiState?.updatePlayer(it) }
        // A Cast device keeps playing while the phone's screen is off or another app is in front.
        // Through the playback, so a pause while the stream still opens sticks once it arrives.
        when {
            isInPictureInPictureMode || playback?.isCasting == true -> Unit

            // With the screen off a video plays on as sound only, streaming no picture, until the screen comes on.
            // A TV whose screen goes off is off.
            !tv && !getSystemService(PowerManager::class.java).isInteractive -> playback?.playSoundOnly(true)

            else -> playback?.pause()
        }
        playback?.savePosition()
        super.onStop()
    }

    override fun onDestroy() {
        // Leaving the player ends playback, on a Cast device too: progress is only saved while it is open.
        if (isFinishing && playback?.isCasting == true) PhoneCast.stop(this)
        // Closed, rather than let go of by Android: a restart doesn't open it again.
        if (isFinishing) playback?.let { uiState?.playerClosed(it.slot.videoId) }
        setVideoView(null)
        endSession()
        playback?.let { (application as QuayApplication).connect.unbind(it) }
        playback?.close()
        super.onDestroy()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && playback?.floatsOnLeave == true) enterPip()
    }

    override fun onPictureInPictureUiStateChanged(pipState: PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(pipState)
        if (Build.VERSION.SDK_INT >= 35 && pipState.isTransitioningToPip) pipTransition = true
    }

    override fun onPictureInPictureModeChanged(inPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPictureMode, newConfig)
        pip = inPictureInPictureMode
        pipTransition = false
        if (!pip && windowStarted) hideSystemBars()
        updatePip()
    }

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun setVideoView(view: View?) {
        if (videoView !== view) {
            videoView?.removeOnLayoutChangeListener(videoLayout)
            videoView = view
            view?.addOnLayoutChangeListener(videoLayout)
        }
        updatePip()
    }

    /** Floats the video, playing or not; one that plays on a Cast device stays there. */
    private fun enterPip(): Boolean {
        if (pipTransition || isInPictureInPictureMode) return true
        if (!supportsPip || isFinishing || playback?.isCasting != false) return false
        val params = pipParams() ?: return false
        pipTransition = true
        val entered = runCatching { enterPictureInPictureMode(params.androidParams()) }.getOrDefault(false)
        if (!entered) pipTransition = false
        return entered
    }

    private fun updatePip(fromVideoLayout: Boolean = false) {
        if (!supportsPip || isFinishing) return
        if (isInPictureInPictureMode && !fromVideoLayout) return
        val params = pipParams() ?: return
        if (params == lastPipParams) return
        setPictureInPictureParams(params.androidParams())
        lastPipParams = params
    }

    private fun pipParams(): PipParams? {
        val session = playback ?: return null
        val player = session.player
        val rect = Rect().takeIf { videoView?.getGlobalVisibleRect(it) == true && !it.isEmpty } ?: lastPipParams?.rect
        return PipParams(player.videoSize.aspect(), rect, autoEnter = session.floatsOnLeave)
    }

    private data class PipParams(val aspect: Rational, val rect: Rect?, val autoEnter: Boolean) {
        fun androidParams(): PictureInPictureParams {
            val builder = PictureInPictureParams.Builder().setAspectRatio(aspect).setSourceRectHint(rect)
            if (Build.VERSION.SDK_INT >= 31) builder.setAutoEnterEnabled(autoEnter).setSeamlessResizeEnabled(true)
            return builder.build()
        }
    }

    internal companion object {
        /** Whether this process opened a player yet: a player recreated in one that didn't comes after its death. */
        @Volatile
        private var playerOpenedInProcess = false

        private const val EXTRA_START = "startPositionSeconds"
        private const val EXTRA_PAUSED = "startPaused"
        private const val EXTRA_REPLACES_OPEN = "replacesOpen"
        private const val EXTRA_RESUME = "resume"
        private const val CONNECT_REPORT_MS = 1_000L

        fun intent(
            context: Context,
            slot: PlaybackSlot,
            title: String,
            episodeTitle: String?,
            startPositionSeconds: Double? = null,
            startPaused: Boolean = false,
        ): Intent = Intent(context, PhonePlaybackActivity::class.java)
            .putExtra(EXTRA_START, startPositionSeconds ?: -1.0)
            .putExtra(EXTRA_PAUSED, startPaused)
            .putExtra("profile", slot.profileId)
            .putExtra("titleId", slot.titleId)
            .putExtra("episodeId", slot.episodeId)
            .putExtra("videoId", slot.videoId)
            .putExtra("trailer", slot.trailer)
            .putExtra("title", title)
            .putExtra("episodeTitle", episodeTitle)

        /** [player], an [intent], for someone else to open: the player it opens closes the one open by then. */
        fun replacingOpen(player: Intent): Intent = player.putExtra(EXTRA_REPLACES_OPEN, true)

        /**
         * Brings the open player to the front, from under the app's pages too, where it is once Quay was opened from
         * the launcher over a player that a notification or an assistant had opened.
         */
        fun bringIntent(context: Context): Intent = Intent(context, PhonePlaybackActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)

        /** Brings the open player to the front and plays on. */
        fun resumeIntent(context: Context): Intent = bringIntent(context).putExtra(EXTRA_RESUME, true)

        /** Where [intent] starts playback instead of the saved position, if it says. */
        fun Intent.startPositionSeconds(): Double? = getDoubleExtra(EXTRA_START, -1.0).takeIf { it >= 0 }

        fun Intent.startsPaused(): Boolean = getBooleanExtra(EXTRA_PAUSED, false)

        fun Intent.playbackSlot(): PlaybackSlot? {
            val profile = getStringExtra("profile") ?: return null
            val title = getStringExtra("titleId") ?: return null
            val video = getStringExtra("videoId") ?: return null
            return PlaybackSlot(profile, title, getStringExtra("episodeId"), video, getBooleanExtra("trailer", false))
        }

        fun VideoSize.aspect(): Rational {
            if (height <= 0 || width <= 0) return Rational(16, 9)
            val ratio = (width * pixelWidthHeightRatio / height).coerceIn(0.419f, 2.39f)
            return Rational((ratio * 10_000).toInt(), 10_000)
        }
    }
}

/** What a restart reopens: this video, where it stands, whether it plays; null for a trailer or before it opens. */
internal fun PhonePlayback.savedPlayer(): SavedPlayer? {
    if (trailer || !canSavePlayer) return null
    return SavedPlayer(
        titleId = slot.titleId,
        episodeId = slot.episodeId,
        videoId = slot.videoId,
        title = title,
        subtitle = episode,
        positionMs = status.positionMs / 1_000 * 1_000,
        playing = status.showsPause,
    )
}

/** Ten seconds back and forward beside play and pause in the media notification, as in the player. */
@OptIn(UnstableApi::class)
internal fun seekButtons(): List<CommandButton> = listOf(
    CommandButton.Builder(CommandButton.ICON_SKIP_BACK_10)
        .setPlayerCommand(Player.COMMAND_SEEK_BACK)
        .setDisplayName("Back 10 seconds")
        .setSlots(CommandButton.SLOT_BACK)
        .build(),
    CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_10)
        .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
        .setDisplayName("Forward 10 seconds")
        .setSlots(CommandButton.SLOT_FORWARD)
        .build(),
)

/** Keeps playback in front through buffering and retries while the viewer still wants it to play. */
internal fun ComponentActivity.keepScreenOnWhilePlaying(playback: () -> PhonePlayback?) {
    lifecycleScope.launch {
        snapshotFlow { playback()?.status?.showsPause == true }.distinctUntilChanged().collect { awake ->
            if (awake) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }
}
