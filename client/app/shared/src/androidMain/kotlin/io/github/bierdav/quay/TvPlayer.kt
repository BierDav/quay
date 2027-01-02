package io.github.bierdav.quay

import android.app.PendingIntent
import android.content.Intent
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.tv.TvPlayerDock

/**
 * The TV's player, which plays in [TvActivity] itself rather than in an activity of its own, so it can play on docked
 * in a corner of the pages ([dock]) and go into picture in picture with them. Like [PhonePlaybackActivity] it drives
 * the media notification and media keys through a [MediaSession], carries out and reports Connect's commands, and
 * closes once its profile is no longer the open one.
 */
@OptIn(UnstableApi::class)
internal class TvPlayer(private val activity: ComponentActivity, private val app: QuayApplication) {
    /** What plays, full screen or docked; null while nothing does. */
    var playback by mutableStateOf<PhonePlayback?>(null)
        private set

    /** The player's place on screen; stopping it there ("Now playing") closes the player. */
    val dock = TvPlayerDock(onStop = ::close)

    /** The remote's media keys while the player is full screen; the screen plays, pauses and seeks on them. */
    val keys = MutableSharedFlow<PlayerKey>(extraBufferCapacity = 16)

    /** Called on the player's events, so the activity can keep its picture in picture window to the video's shape. */
    var onPlayerEvents: () -> Unit = {}

    private var mediaSession: MediaSession? = null
    private var uiState: UiStateKeeper? = null
    private var windowStarted = false

    init {
        val scope = activity.lifecycleScope
        activity.keepScreenOnWhilePlaying { playback }
        scope.launch {
            while (true) {
                playback?.let(app.connect::report)
                if (windowStarted || activity.isInPictureInPictureMode) savePlayer()
                delay(CONNECT_REPORT_MS)
            }
        }
        // Signing out or opening another profile closes it, as it closes the phone's player.
        scope.launch {
            app.phoneAuth.state.collect { auth ->
                val current = playback ?: return@collect
                if ((auth as? PhoneAuthState.SignedIn)?.store !== current.store) close()
            }
        }
        // Follows the shared status rather than player events: a stream that fails to open never reaches the player.
        scope.launch {
            snapshotFlow { playback?.status?.controllable == true }.distinctUntilChanged().collect { controllable ->
                val session = mediaSession ?: return@collect
                if (controllable) PlaybackService.show(activity, session) else PlaybackService.hide(session)
            }
        }
    }

    /** Plays [request] full screen in place of whatever played. */
    fun play(active: PhoneAuthState.SignedIn, request: PlaybackRequest) = play(active, request, handedOver = null)

    /** Advances the current profile's player, handing over the next episode's preloaded stream if available. */
    fun playNext(current: PhonePlayback, request: PlaybackRequest): Boolean {
        val active = app.phoneAuth.state.value as? PhoneAuthState.SignedIn ?: return false
        if (playback !== current || current.store !== active.store) return false
        if (!dock.full || activity.isInPictureInPictureMode || current.isCasting) return false
        current.finish()
        play(active, request, current.takePreload(request.videoId))
        return true
    }

    private fun play(active: PhoneAuthState.SignedIn, request: PlaybackRequest, handedOver: PhonePreload?) {
        close()
        val profileId = active.store.profileId.value
        uiState = app.uiState(active.server, profileId).also { it.takeRestoredPlayback() }
        val slot = PlaybackSlot(profileId, request.titleId, request.episodeId, request.videoId, request.trailer)
        val session = PhonePlayback(
            app,
            active.store,
            slot,
            request.title,
            request.subtitle,
            activity.lifecycleScope,
            request.startPositionSeconds,
            handedOver = handedOver,
            startPaused = request.startPaused,
        )
        playback = session
        app.connect.bind(session, ::close)
        session.player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (playback !== session) return
                onPlayerEvents()
                app.connect.report(session)
                if (windowStarted || activity.isInPictureInPictureMode) savePlayer()
            }
        })
        mediaSession = MediaSession.Builder(activity, session.player)
            // Unique, so the next title's session doesn't clash with this one before it is released.
            .setId("quay-tv-playback-${SystemClock.elapsedRealtimeNanos()}")
            .setSessionActivity(
                PendingIntent.getActivity(
                    activity,
                    0,
                    Intent(activity, TvActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setMediaButtonPreferences(seekButtons())
            .setCallback(PlaybackSessionCallback)
            .build()
        dock.show(request.title)
        session.load()
    }

    /** Stops the open title, so a restart goes back to browsing. */
    fun close() = release(clearSavedPlayer = true)

    /** Releases the activity's media resources, leaving a checkpoint when Android destroys the window. */
    fun release(clearSavedPlayer: Boolean) {
        val session = playback ?: return
        if (clearSavedPlayer) uiState?.playerClosed(session.slot.videoId)
        playback = null
        uiState = null
        mediaSession?.let {
            PlaybackService.hide(it)
            it.release()
        }
        mediaSession = null
        // Leaving the player ends playback, on a Cast device too: progress is only saved while it is open.
        if (session.isCasting) PhoneCast.stop(activity)
        app.connect.unbind(session)
        session.close()
        dock.ended()
    }

    /** In front again: the notification Android may have refused from the background can show now. */
    fun onStart() {
        windowStarted = true
        val session = mediaSession ?: return
        if (playback?.status?.controllable == true) PlaybackService.show(activity, session)
    }

    /** Quay left the screen: it pauses, unless it plays on in picture in picture ([pip]) or on a Cast device. */
    fun onStop(pip: Boolean) {
        windowStarted = false
        val session = playback ?: return
        savePlayer()
        if (!pip && !session.isCasting) session.pause()
        session.savePosition()
    }

    private fun savePlayer() {
        playback?.savedPlayer()?.let { uiState?.updatePlayer(it) }
    }

    private companion object {
        const val CONNECT_REPORT_MS = 1_000L
    }
}
