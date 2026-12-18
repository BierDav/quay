package quay.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.restore.SavedPlayer
import quay.ui.shared.restore.UiStateKeeper

/**
 * Keeps [keeper] up to date with what [playback] plays, so a restart reopens it where it stood: once a second while
 * it plays, at once when it pauses or plays, and forgets it once the player closes. Trailers aren't kept.
 */
@Composable
fun KeepPlayerState(keeper: UiStateKeeper?, request: PlaybackRequest, playback: PlayerSession) {
    if (keeper == null || request.trailer) return
    LaunchedEffect(keeper, playback) {
        snapshotFlow {
            // Until it stands where it resumes, its position is where it opened, not where the user left it.
            if (!playback.resumed) return@snapshotFlow null
            request.savedPlayer(positionMs = playback.positionMs / 1_000 * 1_000, playing = playback.status.showsPause)
        }
            .filterNotNull()
            .distinctUntilChanged()
            .collect(keeper::updatePlayer)
    }
    DisposableEffect(keeper, playback) {
        onDispose { keeper.playerClosed(request.videoId) }
    }
}

/** [this] video, standing at [positionMs], [playing] or not. */
fun PlaybackRequest.savedPlayer(positionMs: Long, playing: Boolean): SavedPlayer = SavedPlayer(
    titleId = titleId,
    episodeId = episodeId,
    videoId = videoId,
    title = title,
    subtitle = subtitle,
    positionMs = positionMs,
    playing = playing,
)
