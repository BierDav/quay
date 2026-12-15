package quay.ui.shared.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import kotlinx.coroutines.launch

/** How much the artwork grows toward the pointer, and how much a press squeezes it back. */
private const val HOVER_SCALE = 0.05f
private const val PRESS_SQUISH = 0.035f

/** The extra zoom of the image inside its rounded clip while the card is lifted. */
private const val ARTWORK_ZOOM = 0.06f

/** A soft light across the top-left of the artwork while lifted; the border brightens from rest to hover. */
private const val SHEEN_ALPHA = 0.12f
private const val BORDER_REST_ALPHA = 0.14f
private const val BORDER_LIFT_ALPHA = 0.32f

private val LIFT = 6.dp
private val LIFT_SHADOW = 18.dp
private val FOCUS_RING_GAP = 3.dp
private val FOCUS_RING_WIDTH = 2.dp
private val PROGRESS_REST = 3.dp
private val PROGRESS_LIFT = 5.dp

/**
 * Hover, press and keyboard focus of one media card, as animated values that only layers and draw passes read, so
 * the card never recomposes while it moves. [lift] follows hover or focus, [press] a press, [focus] keyboard focus.
 */
@Stable
internal class CardMotion {
    val interactionSource = MutableInteractionSource()
    val lift = Animatable(0f)
    val press = Animatable(0f)
    val focus = Animatable(0f)
}

@Composable
internal fun rememberCardMotion(): CardMotion {
    val motion = remember { CardMotion() }
    val scheme = MaterialTheme.motionScheme
    val spatial = scheme.defaultSpatialSpec<Float>()
    val fastSpatial = scheme.fastSpatialSpec<Float>()
    val effects = scheme.defaultEffectsSpec<Float>()
    LaunchedEffect(motion, scheme) {
        val state = CardInteractionState()
        motion.interactionSource.interactions.collect { interaction ->
            val before = state.snapshot()
            state.apply(interaction)
            val after = state.snapshot()
            if (before.lifted != after.lifted) launch { motion.lift.animateTo(after.lifted.toFloat(), spatial) }
            if (before.pressed != after.pressed) {
                // A press squeezes in quickly; the release springs back on the slower, bouncier spec.
                val spec: AnimationSpec<Float> = if (after.pressed) fastSpatial else spatial
                launch { motion.press.animateTo(after.pressed.toFloat(), spec) }
            }
            if (before.focused != after.focused) launch { motion.focus.animateTo(after.focused.toFloat(), effects) }
        }
    }
    return motion
}

private fun Boolean.toFloat() = if (this) 1f else 0f

private data class CardInteractionSnapshot(val lifted: Boolean, val pressed: Boolean, val focused: Boolean)

private class CardInteractionState {
    private val hovers = mutableSetOf<HoverInteraction.Enter>()
    private val focuses = mutableSetOf<FocusInteraction.Focus>()
    private val presses = mutableSetOf<PressInteraction.Press>()

    fun snapshot() = CardInteractionSnapshot(
        lifted = hovers.isNotEmpty() || focuses.isNotEmpty(),
        pressed = presses.isNotEmpty(),
        focused = focuses.isNotEmpty(),
    )

    fun apply(interaction: Interaction) {
        when (interaction) {
            is HoverInteraction.Enter -> hovers += interaction
            is HoverInteraction.Exit -> hovers -= interaction.enter
            is FocusInteraction.Focus -> focuses += interaction
            is FocusInteraction.Unfocus -> focuses -= interaction.focus
            is PressInteraction.Press -> presses += interaction
            is PressInteraction.Release -> presses -= interaction.press
            is PressInteraction.Cancel -> presses -= interaction.press
        }
    }
}

/**
 * Makes the whole card (artwork and caption) one click target that reports its hover, press and focus to [motion],
 * without drawing a highlight of its own: [CardArtwork] shows them on the artwork. With a [menu], a right-click,
 * long-press or the keyboard's menu key opens it, and the card stays focusable and long-pressable even when
 * [enabled] is false: then only the primary click does nothing, as for an episode without a video.
 */
internal fun Modifier.mediaCardClickable(
    motion: CardMotion,
    enabled: Boolean = true,
    menu: CardMenuState? = null,
    onClick: () -> Unit,
): Modifier = raisedWhileLifted(motion)
    .then(if (menu != null) Modifier.cardMenuTrigger(menu) else Modifier)
    .combinedClickable(
        interactionSource = motion.interactionSource,
        indication = null,
        enabled = enabled || menu != null,
        role = Role.Button,
        onLongClick = menu?.let { it::openAtLastDown },
        onClick = { if (enabled) onClick() },
    )

/**
 * Draws the card above its siblings for as long as it is lifted, the lift settling back included, so its grown
 * artwork and shadow are never covered by the next card in a row. This is [androidx.compose.ui.zIndex] on the
 * card's root, read from [CardMotion.lift] at placement so the card re-places rather than recomposes.
 */
private fun Modifier.raisedWhileLifted(motion: CardMotion): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) { placeable.place(0, 0, zIndex = motion.lift.value) }
}

/**
 * The artwork of a media card, rounded by [cornerRadius]. Hovering or focusing the card lifts it: it grows a little
 * toward the viewer on a spatial spring with a soft shadow beneath, its border and a faint sheen brighten, and the
 * image (given [Modifier.cardArtworkZoom]) eases further in inside the clip. A press squeezes it, with a ripple on
 * touch; keyboard focus adds a ring that follows the artwork's own corners. Layout never changes, so neighbours
 * stay put.
 */
@Composable
internal fun CardArtwork(
    motion: CardMotion,
    cornerRadius: Dp,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(cornerRadius)
    val ringColor = MaterialTheme.colorScheme.onSurface
    Box(
        modifier = modifier
            .graphicsLayer {
                val lift = motion.lift.value
                val scale = 1f + HOVER_SCALE * lift - PRESS_SQUISH * motion.press.value
                scaleX = scale
                scaleY = scale
                translationY = -LIFT.toPx() * lift
            }
            .drawWithCache {
                val inset = (FOCUS_RING_GAP + FOCUS_RING_WIDTH / 2).toPx()
                val ring = RoundedCornerShape(cornerRadius + FOCUS_RING_GAP + FOCUS_RING_WIDTH / 2)
                    .createOutline(Size(size.width + 2 * inset, size.height + 2 * inset), layoutDirection, this)
                val stroke = Stroke(FOCUS_RING_WIDTH.toPx())
                onDrawWithContent {
                    drawContent()
                    val focus = motion.focus.value
                    if (focus > 0f) {
                        translate(-inset, -inset) { drawOutline(ring, ringColor, alpha = focus, style = stroke) }
                    }
                }
            }
            .graphicsLayer {
                shadowElevation = LIFT_SHADOW.toPx() * motion.lift.value
                this.shape = shape
                clip = true
            }
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .drawWithCache {
                val outline = shape.createOutline(size, layoutDirection, this)
                // Twice the border's width, centred on the clipped edge, leaves exactly 1 dp inside.
                val border = Stroke(2.dp.toPx())
                val sheen = Brush.linearGradient(
                    0f to Color.White,
                    0.55f to Color.Transparent,
                    start = Offset.Zero,
                    end = Offset(size.width, size.height),
                )
                onDrawWithContent {
                    drawContent()
                    val lift = motion.lift.value.coerceIn(0f, 1f)
                    if (lift > 0f) drawRect(sheen, alpha = SHEEN_ALPHA * lift)
                    val borderAlpha = BORDER_REST_ALPHA + (BORDER_LIFT_ALPHA - BORDER_REST_ALPHA) * lift
                    drawOutline(outline, Color.White, alpha = borderAlpha, style = border)
                }
            }
            .indication(
                motion.interactionSource,
                ripple(enableFocusIndication = false, enableHoverIndication = false),
            ),
        content = content,
    )
}

/** Eases the image of a [CardArtwork] further in while the card is lifted, inside the artwork's clip. */
internal fun Modifier.cardArtworkZoom(motion: CardMotion): Modifier = graphicsLayer {
    val zoom = 1f + ARTWORK_ZOOM * motion.lift.value
    scaleX = zoom
    scaleY = zoom
}

/**
 * Caption text of a media card that brightens from [restColor] to [liftColor] as the card lifts. The colour is
 * read while drawing, so the text never recomposes while it changes.
 */
@Composable
internal fun CardText(
    text: String,
    motion: CardMotion,
    style: TextStyle,
    restColor: Color,
    liftColor: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
) {
    BasicText(
        text = text,
        style = style,
        color = { lerp(restColor, liftColor, motion.lift.value.coerceIn(0f, 1f)) },
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/**
 * Watch progress along the bottom of an artwork. It thickens from 3 to 5 dp as [motion] lifts the card; its slot
 * is always 5 dp tall and drawn from the bottom up, so the change never moves anything.
 */
@Composable
internal fun WatchProgressBar(fraction: Float, modifier: Modifier = Modifier, motion: CardMotion? = null) {
    Spacer(
        modifier = modifier.fillMaxWidth().height(PROGRESS_LIFT).drawBehind {
            val lift = motion?.lift?.value?.coerceIn(0f, 1f) ?: 0f
            val height = lerp(PROGRESS_REST, PROGRESS_LIFT, lift).toPx()
            val top = size.height - height
            drawRect(Color.White.copy(alpha = 0.25f), Offset(0f, top), Size(size.width, height))
            drawRect(Color.White, Offset(0f, top), Size(size.width * fraction.coerceIn(0f, 1f), height))
        },
    )
}
