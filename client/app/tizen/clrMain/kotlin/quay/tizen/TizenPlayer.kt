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
import quay.api.generated.models.PlaybackOutputBody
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
import quay.api.generated.models.IntroInterval as IntroRequest

/**
 * Whether the TV's player gets a film's surround sound. The server lists stereo only, unless asked. A 2024 TV plays what it keeps
 * surround sound in, AC-3 and E-AC-3, but the player can't be asked. So a stream that fails with it is opened again in stereo, as is
 * every one after it until the app starts anew.
 */
private class SurroundSound {
    private var failed = false
    private var playing = false

    fun opening() {
        playing = false
    }

    /** "only": the player would take a second version of each language for a language of its own, or switch to it by bandwidth. */
    fun address(stream: String): String {
        playing = !failed
        return if (playing) "$stream?surround=only" else stream
    }

    /** The stream stopped: for [error], or because it stood still for too long. A lost connection says nothing about the sound. */
    fun stopped(error: VideoPlayerError?) {
        if (playing && error !is VideoPlayerError.NetworkError) failed = true
    }
}

/** Streams for the TV's own player: always the server's HLS stream, as in the browser (WebPlayerBackend in app/web). */
private class TizenPlayerBackend(private val platform: TizenPlatformBridge) : PlayerBackend {
    val surround = SurroundSound()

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
            surround.address(playback.streamUrl),
            playback.positionSeconds,
            shareUrl = playback.streamUrl,
            liveDurationSeconds = live,
        )
    }

    override suspend fun setIntro(videoId: String, interval: IntroRequest?) = platform.withApi { client ->
        val response = if (interval == null) client.videos.deleteVideoIntro(videoId) else client.videos.putVideoIntro(videoId, interval)
        check(response.success) { "Could not save the intro marker." }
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
                    // The session tries again a second later at the earliest.
                    snapshotFlow { session.error != null }.collect { if (it) backend.surround.stopped(session.player.error) }
                }
                // Behind another app or the TV's menu nobody watches, and the other app may need the TV's player.
                LifecycleEventEffect(Lifecycle.Event.ON_STOP) { session.pause() }
                remember(session, platform) { TizenPlayerExtras(session, platform.playerDock) }
            },
        )
    }
}
