package quay.ui.shared.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * What a TV remote's ring goes around instead of the focused item's own bounds, such as the artwork of a card that has
 * a caption too: [tvRingFrame] marks it, and [tvRingAround] the item it belongs to.
 */
class TvRingFrame {
    internal var coordinates: LayoutCoordinates? = null
    internal var corner: Dp = Dp.Infinity
    internal var horizontalPadding: Dp = 0.dp
    internal var verticalPadding: Dp = 0.dp
}

/**
 * Marks what the ring goes around while the item of [frame] has focus. Its corners have the radius [corner]; bare text,
 * which has no edge of its own, gets some [padding] to the ring, or [horizontalPadding] at its ends.
 */
fun Modifier.tvRingFrame(
    frame: TvRingFrame,
    corner: Dp = Dp.Infinity,
    padding: Dp = 0.dp,
    horizontalPadding: Dp = padding,
): Modifier = onPlaced {
    frame.coordinates = it
    frame.corner = corner
    frame.horizontalPadding = horizontalPadding
    frame.verticalPadding = padding
}

/**
 * While this item has focus on a TV, the ring goes around [frame] instead of it. Put it before the item's focus target
 * (its `clickable`, say). Nothing off a TV.
 */
@Composable
fun Modifier.tvRingAround(frame: TvRingFrame): Modifier {
    val host = LocalTvFocusHost.current ?: return this
    DisposableEffect(host, frame) { onDispose { if (host.ringFrame === frame) host.ringFrame = null } }
    return onFocusChanged {
        if (it.hasFocus) {
            host.ringFrame = frame
        } else if (host.ringFrame === frame) {
            host.ringFrame = null
        }
    }
}

/**
 * Gives the remote's ring this item's own corners, of the radius [corner], where they are neither those of a pill nor
 * those of a card, and bare text some [padding] to it. Put it before the item's focus target. Nothing off a TV.
 */
@Composable
fun Modifier.tvRingShape(corner: Dp, padding: Dp = 0.dp, horizontalPadding: Dp = padding): Modifier {
    if (LocalTvFocusHost.current == null) return this
    val frame = remember { TvRingFrame() }
    return tvRingAround(frame).tvRingFrame(frame, corner, padding, horizontalPadding)
}
