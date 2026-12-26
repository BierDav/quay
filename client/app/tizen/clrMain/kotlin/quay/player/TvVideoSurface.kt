package quay.player

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import dev.nucleusframework.mediaplayer.TvVideoOutput
import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlin.math.roundToInt

/** Switching between H.264 and HEVC mid-stream can freeze the TV's picture while its sound plays on. */
internal fun inOneCodec(url: String): String = url + (if ('?' in url) "&" else "?") + "video=hevc"

/**
 * The TV plays on a plane of its own under the app's window: this tells it the place and draws a transparent hole there. There is
 * one plane for all players. When this leaves, the picture goes and the sound stays.
 */
@Composable
internal fun TvVideoSurface(player: VideoPlayerState, contentScale: ContentScale, modifier: Modifier) {
    val crop = contentScale == ContentScale.Crop
    // A new node each time: only a change of its place makes one tell the TV again.
    key(player, crop) {
        DisposableEffect(Unit) { onDispose { TvVideoOutput.hide() } }
        Box(
            modifier
                .onGloballyPositioned {
                    val place = it.positionInWindow()
                    TvVideoOutput.place(place.x.roundToInt(), place.y.roundToInt(), it.size.width, it.size.height, crop)
                }
                // Before there is a video, the player's black stays.
                .drawBehind { if (player.hasMedia) drawRect(Color.Transparent, blendMode = BlendMode.Clear) },
        )
    }
}
