package quay.ui.tv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.ProvideTextStyle

/** How much a focused button grows, as Compose for TV's buttons do. */
private const val FOCUSED_BUTTON_SCALE = 1.1f

/** How dark an outlined button is behind its label, which stays readable where a title's picture is bright. */
private const val OUTLINED_BACKING = 0.75f

/** How long a focused button or card takes to grow, and to shrink back once focus moves on. */
private const val FOCUS_SCALE_MS = 150

/**
 * The scale of an item that grows to [scale] while [focused]. Read it only in a `graphicsLayer` block: then each
 * frame of the animation only redraws the item's own layer, without composing or laying out anything again.
 */
@Composable
internal fun animateFocusScale(focused: Boolean, scale: Float): State<Float> =
    animateFloatAsState(if (focused) scale else 1f, tween(FOCUS_SCALE_MS), label = "tv-focus-scale")

/** Room around a button's label; [TvButtonWithIconPadding] when it starts with an icon. */
internal val TvButtonPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
internal val TvButtonWithIconPadding = PaddingValues(start = 12.dp, top = 10.dp, end = 16.dp, bottom = 10.dp)

/**
 * A pill button for the remote, drawn as Compose for TV's filled button, or its outlined one when [outlined]: light
 * and a little larger while focused. It grows in a few frames that only redraw its own layer; its colors and z-index
 * change at once. Compose for TV's buttons animate scale and z-index on every focus change, some 30 frames that each
 * compose and redraw the whole screen, more than a TV's chip keeps up with.
 */
@Composable
internal fun TvButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    outlined: Boolean = false,
    contentPadding: PaddingValues = TvButtonPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val grow = animateFocusScale(focused, FOCUSED_BUTTON_SCALE)
    val colors = MaterialTheme.colorScheme
    val container = when {
        focused -> colors.onSurface
        outlined -> colors.background.copy(alpha = OUTLINED_BACKING)
        else -> colors.surfaceVariant.copy(alpha = 0.8f)
    }
    val outline = if (outlined && !focused) {
        Modifier.border(1.5.dp, colors.onSurfaceVariant.copy(alpha = 0.4f), CircleShape)
    } else {
        Modifier
    }
    Row(
        modifier
            .zIndex(if (focused) 1f else 0f)
            .graphicsLayer {
                scaleX = grow.value
                scaleY = grow.value
            }
            .clip(CircleShape)
            .background(container)
            .then(outline)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .defaultMinSize(minWidth = 58.dp, minHeight = 40.dp)
            .padding(contentPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val ink = if (focused) colors.inverseOnSurface else colors.onSurface.copy(alpha = 0.8f)
        CompositionLocalProvider(LocalContentColor provides ink) {
            ProvideTextStyle(MaterialTheme.typography.labelLarge) { content() }
        }
    }
}
