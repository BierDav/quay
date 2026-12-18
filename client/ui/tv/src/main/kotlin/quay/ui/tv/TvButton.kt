package quay.ui.tv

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.ProvideTextStyle

/** How much a focused button grows, as Compose for TV's buttons do. */
private const val FOCUSED_BUTTON_SCALE = 1.1f

/** Room around a button's label; [TvButtonWithIconPadding] when it starts with an icon. */
internal val TvButtonPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
internal val TvButtonWithIconPadding = PaddingValues(start = 12.dp, top = 10.dp, end = 16.dp, bottom = 10.dp)

/**
 * A pill button for the remote, drawn as Compose for TV's filled button, or its outlined one when [outlined]: light
 * and a little larger while focused. Its focus shows at once, in one frame: Compose for TV's buttons animate scale
 * and z-index on every focus change, some 30 frames that each redraw the whole screen, more than a TV's chip keeps
 * up with.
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
    val colors = MaterialTheme.colorScheme
    val container = when {
        focused -> colors.onSurface
        outlined -> Color.Transparent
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
                val scale = if (focused) FOCUSED_BUTTON_SCALE else 1f
                scaleX = scale
                scaleY = scale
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
