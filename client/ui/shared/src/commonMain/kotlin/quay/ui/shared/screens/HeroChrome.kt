@file:Suppress("MatchingDeclarationName") // Shared hero building blocks, not just the HeroScrim enum.

package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import quay.ui.shared.tmdbLogoUrl
import quay.ui.shared.tv.tvRememberFocus

/** How a full-bleed title hero darkens its artwork so text on it stays readable. */
internal enum class HeroScrim {
    /** Copy sits on the left over the artwork (desktop, tablets). */
    WIDE,

    /** Copy sits below the artwork; only the bottom edge fades into the page. */
    NARROW,

    /** Copy is centered over the lower part of the artwork (phone home hero). */
    NARROW_OVERLAY,
}

/**
 * Draws the hero scrim over a [size]d artwork. The gradients are laid out over [size] alone; [bleed] only paints
 * their end colours further past every edge.
 *
 * Every fade eases in and out ([fade]), so neither its start nor the artwork's bottom edge shows: the artwork
 * runs to the bottom and arrives there fully covered by [background], the page it sits on.
 */
internal fun DrawScope.drawHeroScrim(
    scrim: HeroScrim,
    background: Color,
    bleed: Float = 0f,
    blendMode: BlendMode = DrawScope.DefaultBlendMode,
) {
    // Where the artwork starts fading into the page: lower where less copy sits on it.
    val fadeStart = when (scrim) {
        HeroScrim.NARROW_OVERLAY -> 0.34f
        HeroScrim.NARROW -> 0.46f
        HeroScrim.WIDE -> 0.5f
    }
    val stops = fade(0f, TOP_SHADE_END, Color.Black, TOP_SHADE_ALPHA, 0f) +
        fade(fadeStart, 1f, background, 0f, 1f)
    val vertical = Brush.verticalGradient(*stops.toTypedArray(), startY = 0f, endY = size.height)
    val topLeft = Offset(-bleed, -bleed)
    val area = Size(size.width + 2 * bleed, size.height + 2 * bleed)
    drawRect(vertical, topLeft, area, blendMode = blendMode)
    if (scrim == HeroScrim.WIDE) {
        val horizontal = listOf(0f to background.copy(alpha = WIDE_EDGE_ALPHA)) +
            fade(WIDE_SIDE_HOLD, WIDE_SIDE_END, background, WIDE_SIDE_ALPHA, 0f)
        drawRect(
            Brush.horizontalGradient(*horizontal.toTypedArray(), startX = 0f, endX = size.width),
            topLeft,
            area,
            blendMode = blendMode,
        )
    }
}

/** The light shade under the status bar, and where it has faded out. */
private const val TOP_SHADE_ALPHA = 0.28f
private const val TOP_SHADE_END = 0.24f

/**
 * The wide hero's shade behind its copy on the start side: nearly opaque at the window's edge, easing to
 * [WIDE_SIDE_ALPHA] by [WIDE_SIDE_HOLD], then faded out by [WIDE_SIDE_END].
 */
private const val WIDE_EDGE_ALPHA = 0.99f
private const val WIDE_SIDE_ALPHA = 0.93f
private const val WIDE_SIDE_HOLD = 0.3f
private const val WIDE_SIDE_END = 0.78f

/** How many steps a [fade] samples its curve at: enough that no step shows. */
private const val FADE_STEPS = 16

/**
 * Gradient stops from [start] to [end] that take [color] from alpha [from] to [to] along a smootherstep, which
 * leaves and arrives with no slope at all, so neither end of the fade draws a line.
 */
internal fun fade(start: Float, end: Float, color: Color, from: Float, to: Float): List<Pair<Float, Color>> =
    (0..FADE_STEPS).map { i ->
        val t = i / FADE_STEPS.toFloat()
        val eased = t * t * t * (t * (t * 6f - 15f) + 10f)
        start + (end - start) * t to color.copy(alpha = from + (to - from) * eased)
    }

/**
 * Darkens this node's artwork with the hero [scrim], drawn as one picture with it. Drawn as a sibling, the scrim
 * and the artwork each blend their own partly covered pixel wherever an edge falls between pixels (a page halfway
 * through a swipe, a stretched list), and a line of raw artwork shows along it. Here the scrim paints only where
 * the artwork is (source-atop, in a layer of its own) and reaches past every edge, so it covers each pixel of the
 * artwork exactly as much as the artwork covers it.
 */
internal fun Modifier.heroScrim(scrim: HeroScrim, background: Color, videoPlane: Boolean = false): Modifier {
    // On TV the preview clears the window to reveal video underneath. An offscreen layer would clear only
    // the artwork, leaving the opaque page behind it. The preview only plays on a settled page.
    if (videoPlane) {
        return drawWithContent {
            drawContent()
            drawHeroScrim(scrim, background)
        }
    }
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            drawHeroScrim(scrim, background, bleed = SCRIM_BLEED_PX, blendMode = BlendMode.SrcAtop)
        }
}

/** How far, in pixels, the scrim reaches past the artwork's edges: past any pixel the edge only partly covers. */
private const val SCRIM_BLEED_PX = 2f

/** The title's TMDB logo, falling back to the name in a bold display face when there is none. */
@Composable
internal fun TitleLogo(
    name: String,
    logoPath: String?,
    large: Boolean,
    centered: Boolean,
    modifier: Modifier = Modifier,
) {
    val logoUrl = tmdbLogoUrl(logoPath)
    var logoFailed by remember(logoUrl) { mutableStateOf(false) }
    if (logoUrl != null && !logoFailed) {
        TitleLogoImage(
            url = logoUrl,
            contentDescription = name,
            alignment = if (centered) Alignment.BottomCenter else Alignment.BottomStart,
            onError = { logoFailed = true },
            modifier = modifier
                .widthIn(max = if (large) 380.dp else 280.dp)
                .heightIn(max = if (large) 120.dp else 92.dp),
        )
    } else {
        Text(
            text = name,
            style = (if (large) MaterialTheme.typography.displayMedium else MaterialTheme.typography.displaySmall)
                .copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.8).sp),
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}

/** The height of the hero's buttons: [WatchNowPill] and the [HeroTextButton]s beside or instead of it. */
internal val HeroButtonHeight = 60.dp

/**
 * How far each hero button may be squeezed while its neighbour is pressed: [WatchNowPill]'s label can shrink a
 * little, More gives up part of its padding (its label overflows into it, centred, so it never clips).
 */
private val WatchCompressionLimit = 16.dp
private val MoreCompressionLimit = 20.dp

/**
 * The hero's watch button and More as one Material 3 Expressive button group: pressing either widens it with the
 * expressive spring while its neighbour yields the room, and its corners morph from round to the pressed shape.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HeroWatchButtons(
    label: String,
    subtitle: String,
    moreLabel: String,
    onPlay: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
    watchModifier: Modifier = Modifier,
) {
    val watchInteractions = remember { MutableInteractionSource() }
    val moreInteractions = remember { MutableInteractionSource() }
    ButtonGroup(
        overflowIndicator = {},
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        customItem(
            buttonGroupContent = {
                WatchNowPill(
                    label,
                    subtitle,
                    onPlay,
                    watchModifier.weight(1f)
                        .animateWidth(watchInteractions, WatchCompressionLimit)
                        .testTag(HERO_WATCH_TAG),
                    watchInteractions,
                )
            },
            menuContent = {},
        )
        customItem(
            buttonGroupContent = {
                HeroTextButton(
                    moreLabel,
                    onMore,
                    Modifier.animateWidth(moreInteractions, MoreCompressionLimit).testTag(HERO_MORE_TAG),
                    interactionSource = moreInteractions,
                )
            },
            menuContent = {},
        )
    }
}

/**
 * Tall primary button with a play disc on the left and a centred label (plus optional subtitle). Both lines shrink
 * their type rather than clip when the button is narrow.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun WatchNowPill(
    label: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    interactionSource: MutableInteractionSource? = null,
) {
    val colors = MaterialTheme.colorScheme
    val labelStyle = MaterialTheme.typography.titleMedium
    val subtitleStyle = MaterialTheme.typography.bodySmall
    Button(
        onClick = onClick,
        shapes = ButtonDefaults.shapesFor(HeroButtonHeight),
        modifier = modifier.tvRememberFocus().height(HeroButtonHeight),
        contentPadding = PaddingValues(start = 10.dp, end = 14.dp),
        interactionSource = interactionSource,
    ) {
        Box(
            Modifier.size(40.dp).background(colors.onPrimary.copy(alpha = 0.85f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Rounded.PlayArrow,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(22.dp),
            )
        }
        Column(Modifier.weight(1f).padding(start = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                label,
                style = labelStyle,
                maxLines = 1,
                autoSize = TextAutoSize.StepBased(MinLabelSize, labelStyle.fontSize),
            )
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = subtitleStyle,
                    color = colors.onPrimary.copy(alpha = 0.78f),
                    maxLines = 1,
                    autoSize = TextAutoSize.StepBased(MinLabelSize, subtitleStyle.fontSize),
                )
            }
        }
    }
}

/** The smallest the watch button's lines shrink to on the narrowest phones. */
private val MinLabelSize = 10.sp

/**
 * A button with only a label, as tall as [WatchNowPill] and as wide as its label: filled in the primary colour when
 * [primary] (Explore), translucent otherwise (More). It morphs to the pressed shape like every expressive button.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HeroTextButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    interactionSource: MutableInteractionSource? = null,
) {
    val colors = MaterialTheme.colorScheme
    Button(
        onClick = onClick,
        shapes = ButtonDefaults.shapesFor(HeroButtonHeight),
        modifier = modifier.tvRememberFocus().height(HeroButtonHeight),
        colors = if (primary) {
            ButtonDefaults.buttonColors()
        } else {
            ButtonDefaults.buttonColors(
                containerColor = colors.surfaceContainer.copy(alpha = 0.92f),
                contentColor = colors.onSurface,
            )
        },
        contentPadding = PaddingValues(horizontal = 28.dp),
        interactionSource = interactionSource,
    ) {
        // Measured at its full width and centred, so a squeezed button eats into its padding, never the label.
        Text(
            label,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.wrapContentWidth(unbounded = true),
        )
    }
}

/** Secondary translucent pill with an icon (Trailer). */
@Composable
internal fun HeroPillButton(label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier.tvRememberFocus(),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}
