package quay.tizen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nucleusframework.mediaplayer.VideoPlayerError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import quay.api.generated.models.PlaybackOutputBody
import quay.data.download.masterAddress
import quay.data.model.TitleId
import quay.data.model.Track
import quay.data.sync.ProfileSyncStore
import quay.tizen.auth.TizenAuth
import quay.ui.player.ConnectPlayerEffect
import quay.ui.player.FullscreenTransition
import quay.ui.player.KeepPlayerState
import quay.ui.player.PlayerBackend
import quay.ui.player.PlayerConnect
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerScreen
import quay.ui.player.PlayerSession
import quay.ui.player.PlayerStream
import quay.ui.player.PlayerWindow
import quay.ui.player.PointerActivity
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.restorePlayback
import quay.ui.shared.tv.TvPlayerDock
import quay.youtube.YouTubeStreamResolver

/**
 * Whether the TV's player gets a film's surround sound. The server lists stereo only, unless asked. A 2024 TV plays what it keeps
 * surround sound in, AC-3 and E-AC-3, but the player can't be asked. So once it says that it can't, everything plays in stereo for as
 * long as the profile is open, as in the browser until its page loads anew (surround.mjs). It belongs to [TizenPlatformBridge]: the player
 * and all that is remembered in it goes with each film.
 */
class SurroundSound {
    private var works = true

    /** The video that failed with it for another reason, or for none that the player gave. Only this one goes on in stereo. */
    private var stereo: String? = null

    fun address(videoId: String, stream: String): String {
        if (!works || videoId == stereo) return stream
        // With both versions of a language, the player would list it twice, or choose between them by bandwidth.
        return masterAddress(stream, "only")
    }

    /**
     * [videoId] failed with [error], or stood still if that is null. [has] says whether its title has surround sound at all: the server
     * lists stereo where there is none, and then a codec the TV lacks is the picture's.
     */
    fun failed(videoId: String, error: VideoPlayerError?, has: Boolean) {
        // A lost connection says nothing about the sound.
        if (!works || videoId == stereo || error is VideoPlayerError.NetworkError) return
        if (has && error is VideoPlayerError.CodecError && !error.message.contains("Video")) works = false else stereo = videoId
    }
}

/**
 * The stream at [url], in one kind of picture: HEVC where the film has it, or else what it has. The server's list may mix HEVC with
 * H.264 for slow connections. The TV's player changes to such a picture, but the old one stands still while the sound plays on.
 */
private fun inOneCodec(url: String): String = url + (if ('?' in url) "&" else "?") + "video=hevc"

/** A separate HTTP client keeps Quay credentials out of requests to YouTube. Screens supplies a local fake. */
val LocalTrailerResolver = staticCompositionLocalOf { YouTubeStreamResolver() }

/** The TV resolves trailers itself because their URLs are tied to its address. */
private class TizenPlayerBackend(
    private val platform: TizenPlatformBridge,
    private val youtube: YouTubeStreamResolver,
) : PlayerBackend {
    private var trailerHls = false
    private var preferProgressive = false

    override suspend fun openTrailer(youtubeId: String): PlayerStream {
        val stream = youtube.resolve(youtubeId, preferProgressive)
        trailerHls = stream.hls
        return PlayerStream(stream.url)
    }

    /** The master can mix AVC and VP9. If the TV rejects it, try a single MP4 on the next retry. */
    fun trailerFailed(error: VideoPlayerError?) {
        if (trailerHls && (error is VideoPlayerError.CodecError || error is VideoPlayerError.SourceError)) {
            preferProgressive = true
        }
    }

    override suspend fun open(videoId: String): PlayerStream {
        val playback: PlaybackOutputBody = platform.withApi { client ->
            val response = client.videos.startPlayback(videoId)
            check(response.success) { "Could not start playback." }
            response.body()
        }
        // A package the server still makes grows until it ends; the player shows the whole video's duration.
        val live = if (playback.live == true) playback.durationSeconds ?: 0.0 else null
        return PlayerStream(
            inOneCodec(platform.surround.address(videoId, playback.streamUrl)),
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

/** Both TV layouts use the same receiver. Commands run on the scene thread, like remote key presses. */
@Composable
internal fun rememberTvConnect(
    auth: TizenAuth,
    platform: TizenPlatformBridge,
    store: ProfileSyncStore,
    uiState: UiStateKeeper,
): PlayerConnect {
    val scope = rememberCoroutineScope()
    val player = remember(platform) { PlayerConnect(platform, auth.connectIdentity, scope, alwaysPlayHere = true) }
    // A hidden Tizen app cannot bring its player to the front. Rejoin when the TV shows Quay again.
    LifecycleResumeEffect(player) {
        player.connect.start()
        onPauseOrDispose { player.connect.stop() }
    }
    LaunchedEffect(uiState) {
        val restored = uiState.restorePlayback(store, platform) ?: return@LaunchedEffect
        // A phone or the remote may have started another title during the server check.
        if (platform.nowPlaying.value == null) platform.play(restored.request)
    }
    return player
}

/** The player over the app while the bridge has something to play; what it plays is kept in [uiState]. As NowPlaying in app/web. */
@Composable
internal fun NowPlaying(
    platform: TizenPlatformBridge,
    store: ProfileSyncStore,
    scope: CoroutineScope,
    uiState: UiStateKeeper,
    player: PlayerConnect,
) {
    val request by platform.nowPlaying.collectAsStateWithLifecycle()
    val current = request ?: return
    val youtube = LocalTrailerResolver.current
    val backend = remember(platform, youtube, current) { TizenPlayerBackend(platform, youtube) }
    // One player per show: the next episode starts a new session in it.
    key(current.titleId, current.trailer) {
        PlayerScreen(
            request = current,
            processing = player.connect.processing,
            store = store,
            backend = backend,
            hostScope = scope,
            window = TizenPlayerWindow,
            close = platform::closePlayer,
            playNext = platform::play,
            extras = { session ->
                KeepPlayerState(uiState, current, session)
                ConnectPlayerEffect(player.connect, player.receiver, current, session, platform::closePlayer)
                LaunchedEffect(session) {
                    if (current.trailer) {
                        snapshotFlow { session.retryAtMs }.collect { next ->
                            if (next != null && session.streamUrl != null) backend.trailerFailed(session.player.error)
                        }
                        return@LaunchedEffect
                    }
                    val stored = store.session.database.watch { titles().storedVideos(TitleId(current.titleId)) }.first()
                    val has = stored.any { video -> video.audio.any { it.group == Track.SURROUND } }
                    // Set anew by every failure, a second or more before the next try. There is no stream if the server didn't answer.
                    snapshotFlow { session.retryAtMs }.collect { next ->
                        if (next != null && session.streamUrl != null) {
                            platform.surround.failed(current.videoId, session.player.error, has)
                        }
                    }
                }
                // Behind another app or the TV's menu nobody watches, and the other app may need the TV's player.
                LifecycleEventEffect(Lifecycle.Event.ON_STOP) { session.pause() }
                remember(session, platform) { TizenPlayerExtras(session, platform.playerDock) }
            },
        )
    }
}
