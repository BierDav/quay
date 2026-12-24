package quay.ui.shared.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import quay.ui.shared.gutters

private const val SHIMMER_PERIOD_MS = 1_400

/** One shared shimmer sweep per placeholder group, read only while drawing so it never recomposes. */
@Composable
internal fun rememberShimmer(): () -> Float {
    val sweep = rememberInfiniteTransition(label = "shimmer").animateFloat(
        initialValue = -0.4f,
        targetValue = 1.4f,
        animationSpec = infiniteRepeatable(tween(SHIMMER_PERIOD_MS, easing = LinearEasing)),
        label = "shimmer-sweep",
    )
    return remember(sweep) { { sweep.value } }
}

internal fun Modifier.shimmerBlock(sweep: () -> Float, base: Color, highlight: Color, radius: Dp): Modifier =
    drawBehind {
        val corner = CornerRadius(radius.toPx())
        drawRoundRect(base, cornerRadius = corner)
        val center = sweep() * size.width
        val band = size.width.coerceAtLeast(1f) * 0.6f
        drawRoundRect(
            Brush.horizontalGradient(
                0f to Color.Transparent,
                0.5f to highlight,
                1f to Color.Transparent,
                startX = center - band / 2f,
                endX = center + band / 2f,
            ),
            cornerRadius = corner,
        )
    }

/** Placeholder card artwork plus two caption lines, matching the shelves' card anatomy. */
@Composable
private fun SkeletonCard(sweep: () -> Float, width: Dp, aspectRatio: Float, captions: Boolean) {
    val base = MaterialTheme.colorScheme.surfaceContainer
    val highlight = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)
    Column(Modifier.width(width), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(aspectRatio).shimmerBlock(sweep, base, highlight, 20.dp))
        if (captions) {
            Box(
                Modifier.padding(
                    horizontal = 4.dp,
                ).fillMaxWidth(0.72f).height(12.dp).shimmerBlock(sweep, base, highlight, 6.dp),
            )
            Box(
                Modifier.padding(
                    horizontal = 4.dp,
                ).fillMaxWidth(0.38f).height(10.dp).shimmerBlock(sweep, base, highlight, 5.dp),
            )
        }
    }
}

/**
 * Loading stand-in for a horizontal shelf: a header bar and a row of shimmering cards the same size as the real
 * ones, so content drops into place instead of popping in under a spinner.
 */
@Composable
internal fun SkeletonShelf(
    cardWidth: Dp,
    aspectRatio: Float,
    horizontalPadding: Dp,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    captions: Boolean = true,
    count: Int = 10,
) {
    val sweep = rememberShimmer()
    val base = MaterialTheme.colorScheme.surfaceContainer
    val highlight = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (showHeader) {
            Box(
                Modifier.padding(gutters(horizontalPadding)).padding(vertical = 4.dp)
                    .width(168.dp).height(18.dp)
                    .shimmerBlock(sweep, base, highlight, 9.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().clipToBounds().wrapContentWidth(Alignment.Start, unbounded = true)
                .padding(gutters(horizontalPadding)),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            repeat(count) { SkeletonCard(sweep, cardWidth, aspectRatio, captions) }
        }
    }
}

/** Loading stand-in for the home hero: a calm surface with placeholder logo, copy and actions. */
@Composable
internal fun HeroSkeleton(height: Dp, wide: Boolean, horizontalPadding: Dp, modifier: Modifier = Modifier) {
    val sweep = rememberShimmer()
    val base = MaterialTheme.colorScheme.surfaceContainer
    val highlight = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)
    val background = MaterialTheme.colorScheme.background
    Box(
        modifier.fillMaxWidth().height(height)
            .drawBehind {
                drawRect(base.copy(alpha = 0.55f))
                drawHeroScrim(if (wide) HeroScrim.WIDE else HeroScrim.NARROW_OVERLAY, background)
            },
    ) {
        Column(
            modifier = Modifier.align(if (wide) Alignment.BottomStart else Alignment.BottomCenter)
                .padding(gutters(horizontalPadding))
                .padding(bottom = 56.dp),
            horizontalAlignment = if (wide) Alignment.Start else Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.width(280.dp).height(72.dp).shimmerBlock(sweep, base, highlight, 16.dp))
            Box(Modifier.width(200.dp).height(14.dp).shimmerBlock(sweep, base, highlight, 7.dp))
            Box(Modifier.width(360.dp).height(14.dp).shimmerBlock(sweep, base, highlight, 7.dp))
            Box(Modifier.padding(top = 8.dp).width(300.dp).height(60.dp).shimmerBlock(sweep, base, highlight, 30.dp))
        }
    }
}

/**
 * App start splash: the Quay mark's two halves glide together from opposite sides, then breathe gently while the
 * stored session is restored.
 */
@Composable
fun SharedLoadingScreen(modifier: Modifier = Modifier) {
    val enter = remember { Animatable(0f) }
    LaunchedEffect(Unit) { enter.animateTo(1f, tween(durationMillis = 900, easing = FastOutSlowInEasing)) }
    val breathe = rememberInfiniteTransition(label = "splash").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_600, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "splash-breathe",
    )
    val accent = Color(0xFFF25C7A)
    val background = MaterialTheme.colorScheme.background
    Surface(modifier = modifier.fillMaxSize(), color = background) {
        Box(
            modifier = Modifier.fillMaxSize().drawBehind {
                val glow = 0.10f + 0.05f * breathe.value * enter.value
                drawRect(
                    Brush.radialGradient(
                        0f to accent.copy(alpha = glow * enter.value),
                        1f to Color.Transparent,
                        center = center,
                        radius = size.minDimension * 0.45f,
                    ),
                )
            },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(112.dp)) {
                drawQuayMark(accent, progress = enter.value, breathe = breathe.value)
            }
        }
    }
}

/** The two-half-disc Quay mark on a 64-unit grid, with halves offset sideways while [progress] < 1. */
private fun DrawScope.drawQuayMark(color: Color, progress: Float, breathe: Float) {
    val unit = size.minDimension / 64f
    val travel = (1f - progress) * 14f * unit
    val drift = breathe * 1.2f * unit
    val alpha = progress.coerceIn(0f, 1f)
    val radius = 21f * unit
    // Top half: chord along y = 29.75, spanning x 6..48. Bottom half: chord along y = 34.25, spanning x 16..58.
    translate(left = -travel - drift) {
        drawHalfDisc(Offset(27f * unit, 29.75f * unit), radius, top = true, color.copy(alpha = alpha))
    }
    translate(left = travel + drift) {
        drawHalfDisc(Offset(37f * unit, 34.25f * unit), radius, top = false, color.copy(alpha = alpha))
    }
}

private fun DrawScope.drawHalfDisc(center: Offset, radius: Float, top: Boolean, color: Color) {
    val path = Path().apply {
        arcTo(
            rect = Rect(center, radius),
            startAngleDegrees = if (top) 180f else 0f,
            sweepAngleDegrees = 180f,
            forceMoveTo = true,
        )
        close()
    }
    drawPath(path, color)
}
