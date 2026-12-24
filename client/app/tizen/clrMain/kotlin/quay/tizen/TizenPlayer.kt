package quay.tizen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nucleusframework.mediaplayer.VideoPlayerError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import quay.api.generated.models.PlaybackOutputBody
import quay.data.download.masterAddress
import quay.data.sync.ProfileSyncStore
import quay.ui.player.FullscreenTransition
import quay.ui.player.KeepPlayerState
import quay.ui.player.PlayerBackend
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerScreen
import quay.ui.player.PlayerSession
import quay.ui.player.PlayerStream
import quay.ui.player.PlayerWindow
import quay.ui.player.PointerActivity
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.tv.TvPlayerDock

/**
 * Whether the TV's player gets a film's surround sound. The server lists stereo only, unless asked. A 2024 TV plays what it keeps
 * surround sound in, AC-3 and E-AC-3, but the player can't be asked. So after a stream with it failed, everything plays in stereo for as
 * long as the profile is open, as in the browser until its page loads anew (surround.mjs). It belongs to [TizenPlatformBridge]: the player
 * and all that is remembered in it goes with each film.
 */
internal class SurroundSound {
    private var failed = false

    /** The video that stood still with it. That is more often the network than the sound, so only this one goes on in stereo. */
    private var stalled: String? = null

    /** The video that plays with it. */
    private var playing: String? = null

    fun opening() {
        playing = null
    }

    fun address(videoId: String, stream: String): String {
        if (failed || videoId == stalled) return stream
        playing = videoId
        // With both versions of a language, the player would list it twice, or choose between them by bandwidth.
        return masterAddress(stream, "only")
    }

    fun failed(error: VideoPlayerError) {
        // A lost connection says nothing about the sound.
        if (playing != null && error !is VideoPlayerError.NetworkError) failed = true
    }

    fun stoodStill() {
        stalled = playing ?: stalled
    }
}

/**
 * The stream at [url], in one kind of picture: HEVC where the film has it, or else what it has. The server's list may mix HEVC with
 * H.264 for slow connections. The TV's player changes to such a picture, but the old one stands still while the sound plays on.
 */
private fun inOneCodec(url: String): String = url + (if ('?' in url) "&" else "?") + "video=hevc"

/** Streams for the TV's own player: always the server's HLS stream, as in the browser (WebPlayerBackend in app/web). */
private class TizenPlayerBackend(private val platform: TizenPlatformBridge) : PlayerBackend {
    private val surround get() = platform.surround

    override suspend fun open(videoId: String): PlayerStream {
        surround.opening()
        val playback: PlaybackOutputBody = platform.withApi { client ->
            val response = client.videos.startPlayback(videoId)
            check(response.success) { "Could not start playback." }
            response.body()
        }
        // A package the server still makes grows until it ends; the player shows the whole video's duration.
        val live = if (playback.live == true) playback.durationSeconds ?: 0.0 else null
        return PlayerStream(
            inOneCodec(surround.address(videoId, playback.streamUrl)),
            playback.positionSeconds,
            shareUrl = playback.streamUrl,
            liveDurationSeconds = live,
        )
    }
}

/** The TV's whole screen, without a pointer. */
private object TizenPlayerWindow : PlayerWindow {
    override val isFullscreen: Boolean get() = true
    override val canFullscreen: Boolean get() = false
    override val fullscreenTransitions: Flow<FullscreenTransition> = emptyFlow()
    override val pointer: Flow<PointerActivity> = emptyFlow()

    override fun setFullscreen(fullscreen: Boolean) = Unit
    override fun hideCursorUntilMouseMoves() = Unit
}

/** Back docks the playing video in a corner, as in the browser's TV mode. */
private class TizenPlayerExtras(private val session: PlayerSession, private val dock: TvPlayerDock) : PlayerExtras {
    override val videoOnly: Boolean get() = dock.docked

    override fun dockOnBack(): Boolean {
        val status = session.status
        if (!status.playing && !(status.loading && status.playWhenReady)) return false
        dock.dock()
        return true
    }
}

/** The player over the app while the bridge has something to play; what it plays is kept in [uiState]. As NowPlaying in app/web. */
@Composable
internal fun NowPlaying(platform: TizenPlatformBridge, store: ProfileSyncStore, scope: CoroutineScope, uiState: UiStateKeeper) {
    val request by platform.nowPlaying.collectAsStateWithLifecycle()
    val backend = remember(platform) { TizenPlayerBackend(platform) }
    val current = request ?: return
    // One player per show: the next episode starts a new session in it.
    key(current.titleId, current.trailer) {
        PlayerScreen(
            request = current,
            store = store,
            backend = backend,
            hostScope = scope,
            window = TizenPlayerWindow,
            close = platform::closePlayer,
            playNext = platform::play,
            extras = { session ->
                KeepPlayerState(uiState, current, session)
                LaunchedEffect(session) {
                    launch { snapshotFlow { session.player.error }.collect { if (it != null) platform.surround.failed(it) } }
                    // Stopped without an error of the player's. The session tries again a second later at the earliest.
                    snapshotFlow { session.error != null }.collect { stopped ->
                        if (stopped && session.player.error == null) platform.surround.stoodStill()
                    }
                }
                // Behind another app or the TV's menu nobody watches, and the other app may need the TV's player.
                LifecycleEventEffect(Lifecycle.Event.ON_STOP) { session.pause() }
                remember(session, platform) { TizenPlayerExtras(session, platform.playerDock) }
            },
        )
    }
}
