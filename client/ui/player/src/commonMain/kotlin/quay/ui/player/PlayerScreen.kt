package quay.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.createVideoPlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import quay.api.connect.ConnectVideoProcessing
import quay.data.sync.ProfileSyncStore
import quay.player.PlaybackPhase
import quay.ui.shared.NextEpisodeState
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.ProvideArtwork
import quay.ui.shared.rememberNextEpisode
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.TV_SUBTITLE_WIDTH_DP

/**
 * Full-window player for the macOS app and the browser: a [PlayerSession] on Nucleus's player, shown by the screen
 * every platform shares ([PlayerScaffold]). In a macOS window it shapes the window to the movie and lets the traffic
 * lights come and go with the HUD.
 *
 * [extras] runs alongside the session (to publish it to the system's Now Playing, say) and returns the
 * platform's [PlayerExtras]: its picture in picture, AirPlay and Cast buttons, and where the video plays
 * while it isn't here.
 *
 * In a show's credits it offers the next episode, counting down to it ([rememberNextEpisode]); [playNext] opens it,
 * on the player this session loaded for it ahead of the credits, so it starts at once. Without [playNext] the
 * player offers none.
 *
 * [newPlayer] makes the Nucleus player each session plays on; headless tests pass a fake one. The HUD keeps clear of
 * [insets].
 */
@Composable
fun PlayerScreen(
    request: PlaybackRequest,
    store: ProfileSyncStore,
    backend: PlayerBackend,
    hostScope: CoroutineScope,
    window: PlayerWindow,
    close: () -> Unit,
    modifier: Modifier = Modifier,
    playNext: ((PlaybackRequest) -> Unit)? = null,
    processing: StateFlow<List<ConnectVideoProcessing>>? = null,
    newPlayer: () -> VideoPlayerState = { createVideoPlayerState() },
    extras: @Composable (PlayerSession) -> PlayerExtras = { PlayerExtras.None },
    insets: WindowInsets = WindowInsets(0),
) {
    val scope = rememberCoroutineScope()
    val playback = remember(request) { PlayerSession(request, store, backend, hostScope, scope, newPlayer) }
    DisposableEffect(playback) {
        playback.load()
        onDispose { playback.close() }
    }
    val hud = rememberPlayerHud(playback)
    val hostExtras = extras(playback)
    val skips = rememberPlayerSkips(store, request.videoId, playback)
    val next = rememberPlayerNextEpisode(playback, store, request, skips, playNext, hostExtras)
    // Away, the session plays on with nothing of the player in the window: the app underneath has it, its back and its
    // keys, and the window its own shape again.
    if (hostExtras.away) return
    ProvideArtwork(store) {
        PlayerScaffold(
            playback,
            hud,
            window,
            close,
            modifier,
            next = next,
            skips = skips.takeUnless { request.trailer },
            extras = hostExtras,
            insets = insets,
            processingStatus = { if (!request.trailer) PlayerProcessingStatus(request.videoId, processing) },
            onBack = { if (!hostExtras.dockOnBack()) close() },
        ) { frame, videoModifier ->
            Box(videoModifier) {
                hostExtras.VideoSurface(frame.zoom, Modifier.fillMaxSize()) {
                    PlayerVideoSurface(playback.player, frame.zoom.contentScale, Modifier.fillMaxSize())
                }
                PlayerSubtitles(playback, frame.subtitleBottom, Modifier.matchParentSize())
            }
        }
    }
}

/**
 * The episode after [request]'s, offered in its credits, where [skips] says they start ([rememberNextEpisode]), while
 * it plays here rather than somewhere the host's [extras] took it; it starts loading ahead of them
 * ([PlayerSession.preload]) and [playNext] opens it on the player that loaded it.
 */
@Composable
private fun rememberPlayerNextEpisode(
    playback: PlayerSession,
    store: ProfileSyncStore,
    request: PlaybackRequest,
    skips: PlayerSkips,
    playNext: ((PlaybackRequest) -> Unit)?,
    extras: PlayerExtras,
): NextEpisodeState {
    val here = !extras.away && extras.elsewhere == null
    val status = playback.status
    val next = rememberNextEpisode(
        store = store,
        request = request,
        outroStartMs = skips.outroStartMs,
        positionMs = { playback.positionMs },
        durationMs = { playback.episodeDurationMs },
        counting = status.playing || status.phase == PlaybackPhase.ENDED,
        // Setting a skip at the end of an episode is no time to leave it.
        enabled = playNext != null && here && !skips.editing,
    ) { following ->
        if (playNext == null) return@rememberNextEpisode false
        // Left from its credits, the episode counts as watched, however early they start.
        playback.finish()
        playback.handOver(following)
        playNext(following)
        true
    }
    LaunchedEffect(next) { snapshotFlow { next.preload }.collect { if (it) next.next?.let(playback::preload) } }
    return next
}

/** The session's subtitles where the player draws them itself, [bottom] above the bottom edge. */
@Composable
private fun PlayerSubtitles(playback: PlayerSession, bottom: Dp, modifier: Modifier = Modifier) {
    val player = playback.player
    val cues = if (playerOwnsSubtitles) player.cues else emptyList()
    Box(modifier.padding(bottom = bottom), contentAlignment = Alignment.BottomCenter) {
        if (cues.isNotEmpty()) Subtitle(cues, player.subtitleTextStyle, player.subtitleBackgroundColor)
    }
}

@Composable
internal fun Subtitle(cues: List<String>, style: TextStyle, background: Color) {
    CompositionLocalProvider(LocalDensity provides subtitleDensity()) {
        Text(
            cues.joinToString("\n"),
            style = style.copy(textAlign = TextAlign.Center),
            modifier = Modifier.padding(horizontal = 48.dp)
                .background(background, RoundedCornerShape(6.dp))
                .padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/**
 * On a TV, subtitles are as large as on a screen [TV_SUBTITLE_WIDTH_DP] wide, however small the app's own pages are:
 * nobody leans forward to read them.
 */
@Composable
private fun subtitleDensity(): Density {
    val density = LocalDensity.current
    if (!LocalTvMode.current) return density
    val width = LocalWindowInfo.current.containerSize.width
    return Density(width.coerceAtLeast(1) / TV_SUBTITLE_WIDTH_DP, density.fontScale)
}
