package quay.ui.shared

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeProgressive
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import quay.ui.shared.tv.LocalTvMode
import kotlin.math.max

/**
 * The side rail's geometry, the same on every platform that shows one: phones in landscape, tablets, the Mac and
 * the browser. The rail has no surface of its own; pages draw under it and [RailScrim] keeps it readable.
 */
object QuayRail {
    /** Width of the rail's items column, measured from the safe area's start edge (past any display cutout). */
    val Width: Dp = 92.dp

    /** What the rail leaves above its first item, under the status bar and any [railTopPadding] a platform adds. */
    internal val TopGap: Dp = 8.dp

    /** What the rail leaves below Account, above the navigation bar. */
    internal val BottomGap: Dp = 12.dp

    /** Between two items, as Material's rail spaces them. */
    internal val ItemSpacing: Dp = 4.dp

    /**
     * Account leaves the main items for the bottom edge only when at least this much would open up between them;
     * a shorter window (a phone in landscape) centres all items as one group instead.
     */
    internal val MinAccountGap: Dp = 160.dp

    /**
     * How far past the rail's end the scrim keeps fading out: gone before the page's own gutter ends, so it never
     * darkens what a page puts at its start edge, like a title's back button 16dp past the rail.
     */
    internal val ScrimFade: Dp = 14.dp

    /** How far before the rail's end the scrim starts fading: just past the widest label, which ends ~16dp before. */
    internal val ScrimHold: Dp = 12.dp

    /** How strongly the scrim blurs the page where it holds, before easing out with its tint. */
    internal val ScrimBlur: Dp = 24.dp

    /** The scrim's opacity at the window edge and where the fade starts, over whatever content lies beneath. */
    internal const val SCRIM_EDGE_ALPHA = 0.9f
    internal const val SCRIM_HOLD_ALPHA = 0.8f
}

/**
 * Where a page keeps its content clear of: the window's safe area (status and navigation bars, display cutouts,
 * the keyboard) and the app's own navigation (the rail on the start side). Pages may draw backgrounds and artwork
 * under it all the way to the window's edges, and let rows scroll under it, but start their content inside it.
 */
@Suppress("CompositionLocalAllowlist") // The app shell decides where its rail ends; each page reads it to clear it.
internal val LocalPagePadding = staticCompositionLocalOf<PaddingValues?> { null }

/** [LocalPagePadding], or the safe area alone for a page shown outside the app shell. */
@Composable
internal fun pagePadding(): PaddingValues = LocalPagePadding.current ?: WindowInsets.safeDrawing.asPaddingValues()

/**
 * Horizontal padding for content that runs the page's full width and scrolls sideways under the rail and the
 * cutouts: [gutter] inside [pagePadding]'s sides. Rows use it as their content padding, headers as their padding.
 */
@Composable
internal fun gutters(gutter: Dp): PaddingValues {
    val page = pagePadding()
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        start = page.calculateStartPadding(direction) + gutter,
        end = page.calculateEndPadding(direction) + gutter,
    )
}

/** [pagePadding]'s start and end sides alone, for content that clears the rail without scrolling under it. */
@Composable
internal fun pageSides(): PaddingValues = gutters(0.dp)

/**
 * A page's padding beside the rail: [insets] on every side, plus the rail's width on the start side, and at the
 * bottom whichever rises higher: [insets] and the Connect bar above them ([bottom]), or the keyboard ([ime]), which
 * covers both. Read lazily, so an inset that changes (rotation, the keyboard) relayouts the pages that use it without
 * recomposing the shell.
 */
@Stable
internal class RailPagePadding(
    private val insets: WindowInsets,
    private val density: Density,
    private val rail: Dp,
    /** What the page keeps clear of below its insets: the Connect bar, while it shows. */
    private val bottom: Dp = 0.dp,
    private val ime: WindowInsets = WindowInsets(0),
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp =
        side(insets.getLeft(density, layoutDirection), layoutDirection == LayoutDirection.Ltr)

    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp =
        side(insets.getRight(density, layoutDirection), layoutDirection == LayoutDirection.Rtl)

    override fun calculateTopPadding(): Dp = with(density) { insets.getTop(this).toDp() }

    override fun calculateBottomPadding(): Dp = with(density) {
        maxOf(insets.getBottom(this).toDp() + bottom, ime.getBottom(this).toDp())
    }

    private fun side(inset: Int, start: Boolean): Dp = with(density) { inset.toDp() } + if (start) rail else 0.dp

    override fun equals(other: Any?): Boolean =
        other is RailPagePadding && other.insets == insets && other.density == density && other.rail == rail &&
            other.bottom == bottom && other.ime == ime

    override fun hashCode(): Int =
        (((insets.hashCode() * 31 + density.hashCode()) * 31 + rail.hashCode()) * 31 + bottom.hashCode()) * 31 +
            ime.hashCode()
}

/**
 * The navigation rail: [mainItems] from the top, [account] pinned to the bottom when the window is tall enough
 * for [QuayRail.MinAccountGap] between them, otherwise every item centred as one group. It sits inside [insets]
 * (past a cutout on the start side, between the status and navigation bars) and draws nothing behind its items.
 */
@Composable
internal fun QuayNavigationRail(
    insets: WindowInsets,
    mainItems: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    topPadding: Dp = 0.dp,
    account: @Composable () -> Unit,
) {
    Layout(
        contents = listOf(
            {
                Column(verticalArrangement = Arrangement.spacedBy(QuayRail.ItemSpacing)) { mainItems() }
            },
            account,
        ),
        modifier = modifier
            .fillMaxHeight()
            .windowInsetsPadding(insets.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))
            .width(QuayRail.Width)
            .padding(top = QuayRail.TopGap + topPadding, bottom = QuayRail.BottomGap)
            .selectableGroup(),
    ) { (mainMeasurables, accountMeasurables), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val main = mainMeasurables.map { it.measure(loose) }
        val accountItems = accountMeasurables.map { it.measure(loose) }
        val mainHeight = main.sumOf { it.height }
        val accountHeight = accountItems.sumOf { it.height }
        val height = constraints.maxHeight
        val layout = railLayout(
            height = height,
            mainHeight = mainHeight,
            accountHeight = accountHeight,
            spacing = QuayRail.ItemSpacing.roundToPx(),
            minAccountGap = QuayRail.MinAccountGap.roundToPx(),
        )
        layout(constraints.maxWidth, height) {
            var y = layout.mainTop
            for (item in main) {
                item.place((constraints.maxWidth - item.width) / 2, y)
                y += item.height
            }
            y = layout.accountTop
            for (item in accountItems) {
                item.place((constraints.maxWidth - item.width) / 2, y)
                y += item.height
            }
        }
    }
}

/** Where the rail places its two groups in [height] pixels; see [QuayNavigationRail]. */
@Immutable
internal data class RailLayout(val mainTop: Int, val accountTop: Int, val pinned: Boolean)

internal fun railLayout(
    height: Int,
    mainHeight: Int,
    accountHeight: Int,
    spacing: Int,
    minAccountGap: Int,
): RailLayout {
    if (height >= mainHeight + minAccountGap + accountHeight) {
        return RailLayout(mainTop = 0, accountTop = height - accountHeight, pinned = true)
    }
    val group = mainHeight + spacing + accountHeight
    val top = max(0, (height - group) / 2)
    return RailLayout(mainTop = top, accountTop = top + mainHeight + spacing, pinned = false)
}

/**
 * Blurs and darkens whatever scrolls under the rail, so its icons and labels keep their contrast over bright artwork:
 * a live blur of [haze] (the pages) under a tint toward the page [background], both at full strength across the
 * items from the window's physical edge (under any cutout in [insets]), then easing out together past the rail's
 * end with no visible band. Where blur is unsupported, the tint alone keeps the contrast.
 */
@Composable
internal fun RailScrim(haze: HazeState, background: () -> Color, insets: WindowInsets) {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val cutout = if (direction == LayoutDirection.Ltr) {
        insets.getLeft(density, direction)
    } else {
        insets.getRight(density, direction)
    }
    val end = cutout + with(density) { QuayRail.Width.toPx() }
    val fadeEnd = end + with(density) { QuayRail.ScrimFade.toPx() }
    val hold = (end - with(density) { QuayRail.ScrimHold.toPx() }).coerceAtLeast(0f)
    // Right to left, the rail and so the scrim sit at the right edge: the ramp runs the other way.
    val rtl = direction == LayoutDirection.Rtl
    // A TV's web engine (32-bit ARM on a Samsung TV) can't afford the live blur: there the tint alone does it.
    val tv = LocalTvMode.current
    val style = scrimStyle(background(), hold = hold, fadeEnd = fadeEnd, edgeAtEnd = rtl, horizontal = true)
    val tint = if (tv) scrimTint(background(), hold, fadeEnd, edgeAtEnd = rtl, horizontal = true) else null
    Box(
        Modifier.fillMaxHeight()
            .width(with(density) { fadeEnd.toDp() })
            .then(if (tint != null) Modifier.background(tint) else Modifier.hazeBlur(HazeInput.Sources(haze), style)),
    )
}

/**
 * [RailScrim] turned on its side for the bottom navigation bar of phones held upright: blurs and darkens whatever
 * scrolls under the bar, [barHeight] tall on the bottom inset of [insets], with the rail's own ramp and fade, from
 * the window's bottom edge up past the bar's top.
 */
@Composable
internal fun BoxScope.BarScrim(haze: HazeState, background: () -> Color, insets: WindowInsets, barHeight: Dp) {
    val density = LocalDensity.current
    val end = insets.getBottom(density) + with(density) { barHeight.toPx() }
    val fadeEnd = end + with(density) { QuayRail.ScrimFade.toPx() }
    // The bar's items start about as far below its top as the rail's labels end before its edge.
    val hold = (end - with(density) { QuayRail.ScrimHold.toPx() }).coerceAtLeast(0f)
    val style = scrimStyle(background(), hold = hold, fadeEnd = fadeEnd, edgeAtEnd = true, horizontal = false)
    Box(
        Modifier.align(Alignment.BottomCenter)
            .fillMaxWidth()
            .height(with(density) { fadeEnd.toDp() })
            .hazeBlur(input = HazeInput.Sources(haze), style = style),
    )
}

/**
 * The scrim's blur and tint over a strip [fadeEnd] pixels deep along its [horizontal] or vertical axis, with the
 * window's edge at its start or, [edgeAtEnd], at its end: blurred and tinted fully up to [hold] pixels from that
 * edge, then easing out by [fadeEnd], the tint along [railScrimStops].
 */
@Composable
private fun scrimStyle(
    background: Color,
    hold: Float,
    fadeEnd: Float,
    edgeAtEnd: Boolean,
    horizontal: Boolean,
): HazeBlurStyle = remember(background, hold, fadeEnd, edgeAtEnd, horizontal) {
    val edge = if (edgeAtEnd) fadeEnd else 0f
    val far = fadeEnd - edge
    val holdAt = if (edgeAtEnd) fadeEnd - hold else hold
    val tint = scrimTint(background, hold, fadeEnd, edgeAtEnd, horizontal)
    val progressive = if (horizontal) {
        HazeProgressive.horizontalGradient(FastOutSlowInEasing, holdAt, 1f, far, 0f)
    } else {
        HazeProgressive.verticalGradient(FastOutSlowInEasing, holdAt, 1f, far, 0f)
    }
    HazeBlurStyle {
        blurRadius(QuayRail.ScrimBlur)
        noiseFactor(0f)
        backgroundColor(background)
        progressive(progressive)
        colorEffects(listOf(HazeColorEffect.tint(tint)))
        fallbackColorEffect(HazeColorEffect.tint(tint))
    }
}

/** The scrim's tint toward [background] alone, without its blur; see [scrimStyle]. */
private fun scrimTint(background: Color, hold: Float, fadeEnd: Float, edgeAtEnd: Boolean, horizontal: Boolean): Brush {
    val edge = if (edgeAtEnd) fadeEnd else 0f
    val far = fadeEnd - edge
    val stops = railScrimStops(hold / fadeEnd).map { (t, alpha) -> t to background.copy(alpha = alpha) }
        .toTypedArray()
    return if (horizontal) {
        Brush.horizontalGradient(colorStops = stops, startX = edge, endX = far)
    } else {
        Brush.verticalGradient(colorStops = stops, startY = edge, endY = far)
    }
}

/**
 * The scrim's stops along 0..1 of its width: a slight ramp from [QuayRail.SCRIM_EDGE_ALPHA] to
 * [QuayRail.SCRIM_HOLD_ALPHA] at [hold], then a smoothstep down to nothing, sampled finely enough to stay smooth.
 */
internal fun railScrimStops(hold: Float): List<Pair<Float, Float>> {
    val stops = mutableListOf(0f to QuayRail.SCRIM_EDGE_ALPHA, hold to QuayRail.SCRIM_HOLD_ALPHA)
    for (i in 1..SCRIM_FADE_STOPS) {
        val t = i / SCRIM_FADE_STOPS.toFloat()
        val eased = t * t * (3f - 2f * t)
        stops += hold + (1f - hold) * t to QuayRail.SCRIM_HOLD_ALPHA * (1f - eased)
    }
    return stops
}

private const val SCRIM_FADE_STOPS = 8
