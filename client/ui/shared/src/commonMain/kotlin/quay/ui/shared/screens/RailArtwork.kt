package quay.ui.shared.screens

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage

/**
 * Where the active hero sits in the window. Written while the hero is placed and read only in the rail's
 * layout and draw phases, so the rail follows scrolling in the same frame instead of waiting for recomposition.
 */
@Stable
internal class RailArtworkGeometry {
    var top by mutableFloatStateOf(0f)
    var size by mutableStateOf(IntSize.Zero)

    fun update(coordinates: LayoutCoordinates) {
        top = coordinates.positionInWindow().y
        size = coordinates.size
    }
}

/** The artwork the desktop rail mirrors next to the active hero, darkened with the hero's own [scrim]. */
internal data class RailArtwork(val url: String, val geometry: RailArtworkGeometry, val scrim: HeroScrim)

@Suppress("CompositionLocalAllowlist") // Only the active hero provides the desktop rail's artwork.
internal val LocalRailArtwork = staticCompositionLocalOf<((RailArtwork?) -> Unit)?> { null }

@Composable
internal fun Modifier.railArtwork(url: String?, scrim: HeroScrim): Modifier {
    val publish = LocalRailArtwork.current ?: return this
    val geometry = remember { RailArtworkGeometry() }
    val artwork = remember(url, scrim, geometry) { url?.let { RailArtwork(it, geometry, scrim) } }
    SideEffect { publish(artwork) }
    DisposableEffect(publish) { onDispose { publish(null) } }
    // onPlaced runs during the placement pass that moves the hero; onGloballyPositioned catches ancestor moves.
    return onPlaced(geometry::update).onGloballyPositioned(geometry::update)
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
    val geometry = artwork.geometry
    AsyncImage(
        model = artwork.url,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize()
            .layout { measurable, constraints ->
                val heroSize = geometry.size
                val image = measurable.measure(
                    Constraints.fixed(heroSize.width.coerceAtLeast(1), heroSize.height.coerceAtLeast(1)),
                )
                layout(constraints.maxWidth, constraints.maxHeight) {
                    // Right-align so the mirrored copy reflects the hero's near edge into the rail.
                    image.place(constraints.maxWidth - image.width, 0)
                }
            }
            .graphicsLayer {
                translationY = geometry.top
                scaleX = -1f
                val radius = 22.dp.toPx()
                renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
            }
            .drawWithContent {
                drawContent()
                // Same darkening as the hero, mirrored with it, so the rail continues the hero's left edge.
                drawHeroScrim(artwork.scrim, background)
            },
    )
}
