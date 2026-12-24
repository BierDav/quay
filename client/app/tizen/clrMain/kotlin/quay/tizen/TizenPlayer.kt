package quay.tizen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

/**
 * The stream at [url], in one kind of picture: HEVC where the film has it, or else what it has. The server's list may mix HEVC with
 * H.264 for slow connections. The TV's player changes to such a picture, but the old one stands still while the sound plays on.
 */
private fun inOneCodec(url: String): String = url + (if ('?' in url) "&" else "?") + "video=hevc"

/** Streams for the TV's own player: always the server's HLS stream, as in the browser (WebPlayerBackend in app/web). */
private class TizenPlayerBackend(private val platform: TizenPlatformBridge) : PlayerBackend {
    override suspend fun open(videoId: String): PlayerStream {
        val playback: PlaybackOutputBody = platform.withApi { client ->
            val response = client.videos.startPlayback(videoId)
            check(response.success) { "Could not start playback." }
            response.body()
        }
        // A package the server still makes grows until it ends; the player shows the whole video's duration.
        val live = if (playback.live == true) playback.durationSeconds ?: 0.0 else null
        return PlayerStream(
            inOneCodec(playback.streamUrl),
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
                // Behind another app or the TV's menu nobody watches, and the other app may need the TV's player.
                LifecycleEventEffect(Lifecycle.Event.ON_STOP) { session.pause() }
                remember(session, platform) { TizenPlayerExtras(session, platform.playerDock) }
            },
        )
    }
}
