package quay.ui.shared.screens

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlin.math.roundToInt

internal data class RailArtwork(val url: String, val top: Int, val size: IntSize, val pageOffset: Float)

private data class ArtworkBounds(val top: Int, val size: IntSize)

@Suppress("CompositionLocalAllowlist") // Only the active hero provides the desktop rail's artwork.
internal val LocalRailArtwork = staticCompositionLocalOf<((RailArtwork?) -> Unit)?> { null }

@Composable
internal fun Modifier.railArtwork(url: String?, pageOffset: () -> Float = { 0f }): Modifier {
    val publish = LocalRailArtwork.current ?: return this
    var bounds by remember { mutableStateOf<ArtworkBounds?>(null) }
    val shift = pageOffset()
    val artwork = bounds?.let { frame -> url?.let { RailArtwork(it, frame.top, frame.size, shift) } }
    SideEffect { publish(artwork) }
    DisposableEffect(publish) { onDispose { publish(null) } }
    return onGloballyPositioned { coordinates ->
        bounds = ArtworkBounds(coordinates.positionInWindow().y.roundToInt(), coordinates.size)
    }
}

@Composable
internal fun RailArtworkBackdrop(artwork: RailArtwork?, background: Color, modifier: Modifier = Modifier) {
    updateTransition(artwork, label = "rail-artwork").Crossfade(
        modifier = modifier.clipToBounds().background(background),
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        contentKey = { it?.url },
    ) { frame ->
        if (frame != null) RailArtworkImage(frame, background)
    }
}

@Composable
private fun RailArtworkImage(artwork: RailArtwork, background: Color) {
    AsyncImage(
        model = artwork.url,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize().drawWithContent {
            drawContent()
            drawRect(
                Brush.verticalGradient(
                    0.45f to Color.Transparent,
                    1f to background,
                    startY = artwork.top.toFloat(),
                    endY = (artwork.top + artwork.size.height).toFloat(),
                ),
            )
        }.layout { measurable, constraints ->
            val image = measurable.measure(Constraints.fixed(artwork.size.width, artwork.size.height))
            val radius = 22.dp.toPx()
            val shift = (24.dp.toPx() * (1f + artwork.pageOffset.coerceIn(-1f, 1f))).roundToInt()
            layout(constraints.maxWidth, constraints.maxHeight) {
                // Reflect the hero's near edge into the rail without changing the hero's viewport.
                image.placeWithLayer(constraints.maxWidth - image.width + shift, artwork.top) {
                    scaleX = -1f
                    renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
                }
            }
        },
    )
}
