package quay.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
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
import quay.ui.shared.rememberOutroStartMs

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
    val next = rememberPlayerNextEpisode(playback, store, request, playNext, hostExtras)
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
            extras = hostExtras,
            insets = insets,
            processingStatus = { if (!request.trailer) PlayerProcessingStatus(request.videoId, processing) },
            onBack = { if (!hostExtras.dockOnBack()) close() },
        ) { frame, videoModifier ->
            Box(videoModifier) {
                PlayerVideoSurface(playback.player, frame.zoom.contentScale, Modifier.fillMaxSize())
                PlayerSubtitles(playback, frame.subtitleBottom, Modifier.matchParentSize())
            }
        }
    }
}

/**
 * The episode after [request]'s, offered in its credits ([rememberNextEpisode]) while it plays here rather than
 * somewhere the host's [extras] took it; it starts loading ahead of them ([PlayerSession.preload]) and [playNext]
 * opens it on the player that loaded it.
 */
@Composable
private fun rememberPlayerNextEpisode(
    playback: PlayerSession,
    store: ProfileSyncStore,
    request: PlaybackRequest,
    playNext: ((PlaybackRequest) -> Unit)?,
    extras: PlayerExtras,
): NextEpisodeState {
    val here = !extras.away && extras.elsewhere == null
    val status = playback.status
    val next = rememberNextEpisode(
        store = store,
        request = request,
        outroStartMs = rememberOutroStartMs(store, request.videoId),
        positionMs = { playback.positionMs },
        durationMs = { playback.episodeDurationMs },
        counting = status.playing || status.phase == PlaybackPhase.ENDED,
        enabled = playNext != null && here,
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
    // The spring that lowers the subtitles swings past its target: below 0 as the player docks, where that is 0.
    val gap = bottom.coerceAtLeast(0.dp)
    Box(modifier.padding(start = 48.dp, end = 48.dp, bottom = gap), contentAlignment = Alignment.BottomCenter) {
        if (cues.isNotEmpty()) {
            Text(
                cues.joinToString("\n"),
                style = player.subtitleTextStyle.copy(textAlign = TextAlign.Center),
                modifier = Modifier.background(player.subtitleBackgroundColor, RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}
