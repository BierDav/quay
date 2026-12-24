package quay.ui.shared

import androidx.compose.animation.core.Easing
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
import androidx.compose.ui.draw.drawWithContent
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

    /** On a TV, room between two items for the remote's ring around one of them. */
    internal val TvItemSpacing: Dp = 12.dp

    /**
     * Account leaves the main items for the bottom edge only when at least this much would open up between them;
     * a shorter window (a phone in landscape) centres all items as one group instead.
     */
    internal val MinAccountGap: Dp = 160.dp

    /**
     * How far past the rail's end (or the bottom bar's top) the scrim's gradient runs on, so it can ease out without
     * an edge: about as far as a page's gutter, where a row's first card or a title's back button starts, which it
     * touches only lightly.
     */
    internal val ScrimReach: Dp = 30.dp

    /** How strongly the scrim blurs the page at the window's edge, easing out from there to the rail's end. */
    internal val ScrimBlur: Dp = 24.dp

    /** The scrim's tint at the window's edge, over whatever content lies beneath; see [scrimStrength]. */
    internal const val SCRIM_EDGE_ALPHA = 0.95f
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
    val spacing = if (LocalTvMode.current) QuayRail.TvItemSpacing else QuayRail.ItemSpacing
    Layout(
        contents = listOf(
            {
                Column(verticalArrangement = Arrangement.spacedBy(spacing)) { mainItems() }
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
            spacing = spacing.roundToPx(),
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
 * Darkens and blurs whatever scrolls under the rail, so its icons and labels keep their contrast over bright artwork.
 * A tint toward the page [background] runs as one gradient from the window's physical edge (under any cutout in
 * [insets]) to [QuayRail.ScrimReach] past the rail's end, strongest at the edge and easing out along [scrimStrength]
 * to nothing, with no band where it stops. Under it, a live blur of [haze] (the pages) eases out the same way but
 * ends at the rail's end: a page's content starts there, and only what scrolls under the rail is blurred. The tint
 * alone keeps the contrast, so where blur is unsupported, and on a TV, the scrim is the tint.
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
    val rail = cutout + with(density) { QuayRail.Width.toPx() }
    val length = rail + with(density) { QuayRail.ScrimReach.toPx() }
    // Right to left, the rail and so the scrim sit at the right edge: the gradient runs the other way.
    val rtl = direction == LayoutDirection.Rtl
    val tint = scrimTint(background(), length, edgeAtEnd = rtl, horizontal = true)
    val tv = LocalTvMode.current
    // The blur sits at the start, the window's edge in either direction, with the tint drawn over it.
    Box(
        Modifier.fillMaxHeight().width(with(density) { length.toDp() }).drawWithContent {
            drawContent()
            drawRect(tint)
        },
    ) {
        // A TV's web engine (32-bit ARM on a Samsung TV) can't afford the live blur: there the tint alone does it.
        if (!tv) {
            val blur = scrimBlur(background(), rail, edgeAtEnd = rtl, horizontal = true)
            Box(Modifier.fillMaxHeight().width(with(density) { rail.toDp() }).hazeBlur(HazeInput.Sources(haze), blur))
        }
    }
}

/**
 * [RailScrim] turned on its side for the bottom navigation bar of phones held upright: darkens whatever scrolls under
 * the bar, [barHeight] tall on the bottom inset of [insets], with the rail's own gradient from the window's bottom
 * edge to [QuayRail.ScrimReach] above the bar's top, and blurs it up to the bar's top, where a page's content ends.
 */
@Composable
internal fun BoxScope.BarScrim(haze: HazeState, background: () -> Color, insets: WindowInsets, barHeight: Dp) {
    val density = LocalDensity.current
    val bar = insets.getBottom(density) + with(density) { barHeight.toPx() }
    val length = bar + with(density) { QuayRail.ScrimReach.toPx() }
    val tint = scrimTint(background(), length, edgeAtEnd = true, horizontal = false)
    if (!LocalTvMode.current) {
        val blur = scrimBlur(background(), bar, edgeAtEnd = true, horizontal = false)
        Box(
            Modifier.align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(with(density) { bar.toDp() })
                .hazeBlur(input = HazeInput.Sources(haze), style = blur),
        )
    }
    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(with(density) { length.toDp() }).background(tint))
}

/**
 * The scrim's blur, without a tint of its own, over a strip [length] pixels deep along its [horizontal] or vertical
 * axis, with the window's edge at its start or, [edgeAtEnd], at its end: strongest at that edge, easing out along
 * [scrimStrength] to nothing at the strip's other end.
 */
@Composable
private fun scrimBlur(background: Color, length: Float, edgeAtEnd: Boolean, horizontal: Boolean): HazeBlurStyle =
    remember(background, length, edgeAtEnd, horizontal) {
        val edge = if (edgeAtEnd) length else 0f
        val far = length - edge
        // The blur's intensity eases from 1 at the edge to 0 at the far end, 1 - easing(t) being the scrim's strength.
        val easing = Easing { 1f - scrimStrength(it) }
        val progressive = if (horizontal) {
            HazeProgressive.horizontalGradient(easing, edge, 1f, far, 0f)
        } else {
            HazeProgressive.verticalGradient(easing, edge, 1f, far, 0f)
        }
        HazeBlurStyle {
            blurRadius(QuayRail.ScrimBlur)
            noiseFactor(0f)
            backgroundColor(background)
            progressive(progressive)
            // The tint drawn over the blur does the darkening, here and where blur is unsupported.
            colorEffects(emptyList())
            fallbackColorEffect(HazeColorEffect.tint(Color.Transparent))
        }
    }

/** The scrim's tint toward [background], drawn over its blur: [scrimStops] along a strip [length] pixels deep. */
private fun scrimTint(background: Color, length: Float, edgeAtEnd: Boolean, horizontal: Boolean): Brush {
    val edge = if (edgeAtEnd) length else 0f
    val far = length - edge
    val stops = scrimStops().map { (t, alpha) -> t to background.copy(alpha = alpha) }.toTypedArray()
    return if (horizontal) {
        Brush.horizontalGradient(colorStops = stops, startX = edge, endX = far)
    } else {
        Brush.verticalGradient(colorStops = stops, startY = edge, endY = far)
    }
}

/**
 * How strong the scrim is [t] of the way from the window's edge (0) to its far end (1): full at the edge, easing out
 * to nothing with no slope left where it ends, so no line shows there. It falls slowly at first, keeping most of its
 * strength under the rail's labels (which end two thirds of the way along) for their contrast, and fastest past them.
 */
internal fun scrimStrength(t: Float): Float {
    val x = t.coerceIn(0f, 1f)
    val fall = 1f - x * x * x * x * x
    return fall * fall
}

/** The scrim's tint stops along 0..1 of its length: [scrimStrength] scaled to [QuayRail.SCRIM_EDGE_ALPHA]. */
internal fun scrimStops(): List<Pair<Float, Float>> = (0..SCRIM_STOPS).map { i ->
    val t = i / SCRIM_STOPS.toFloat()
    t to QuayRail.SCRIM_EDGE_ALPHA * scrimStrength(t)
}

private const val SCRIM_STOPS = 16
