package quay.ui.shared.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlin.math.roundToInt

/** The backdrop and its existing fade, sampled independently of the hero's lettering. */
@Stable
class LogoBackdrop internal constructor() {
    internal var pixels by mutableStateOf<LogoBackdropPixels?>(null)
    internal var bounds by mutableStateOf<Rect?>(null)
}

@Suppress("CompositionLocalAllowlist") // Hero artwork and its lettering are rendered in sibling subtrees.
val LocalLogoBackdrop = staticCompositionLocalOf<LogoBackdrop?> { null }

@Composable
fun rememberLogoBackdrop(artworkKey: Any?): LogoBackdrop = remember(artworkKey) { LogoBackdrop() }

/** Records the already styled artwork, then reads it only when the image finishes loading or its size changes. */
@Composable
fun Modifier.sampleLogoBackdrop(backdrop: LogoBackdrop, ready: Boolean): Modifier {
    val artwork = rememberGraphicsLayer()
    val sample = rememberGraphicsLayer()
    val drawn = remember(backdrop, ready) { Channel<Unit>(Channel.CONFLATED) }
    val capture = remember(drawn) { BackdropCapture() }
    LaunchedEffect(drawn) {
        for (ignored in drawn) {
            withFrameNanos { }
            backdrop.pixels = try {
                LogoBackdropPixels(sample.toImageBitmap())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }
    return onGloballyPositioned { backdrop.bounds = it.logoBoundsInRoot() }.drawWithContent {
        val width = size.width.roundToInt()
        val height = size.height.roundToInt()
        val fullSize = IntSize(width, height)
        if (!ready || fullSize == capture.size || minOf(width, height) <= 0) {
            drawContent()
        } else {
            artwork.record { this@drawWithContent.drawContent() }
            drawLayer(artwork)
            capture.size = fullSize
            val scale = (BACKDROP_SAMPLE_EDGE.toFloat() / maxOf(width, height)).coerceAtMost(1f)
            val sampleSize =
                IntSize((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
            sample.record(size = sampleSize) {
                drawContext.transform.scale(scale, scale, Offset.Zero)
                drawLayer(artwork)
            }
            drawn.trySend(Unit)
        }
    }
}

private class BackdropCapture(var size: IntSize = IntSize.Zero)

internal fun LayoutCoordinates.logoBoundsInRoot(): Rect =
    Rect(positionInRoot(), Size(size.width.toFloat(), size.height.toFloat()))

internal class LogoBackdropPixels(bitmap: ImageBitmap) {
    private val map = bitmap.toPixelMap()

    /** Sample in normalized backdrop coordinates. Outside the artwork, the caller uses its page colour. */
    fun at(x: Float, y: Float) = if (inBackdrop(x) && inBackdrop(y)) {
        map[(x * map.width).toInt().coerceAtMost(map.width - 1), (y * map.height).toInt().coerceAtMost(map.height - 1)]
    } else {
        null
    }
}

private fun inBackdrop(value: Float): Boolean = value >= 0f && value < 1f

private const val BACKDROP_SAMPLE_EDGE = 512
