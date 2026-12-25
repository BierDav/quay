package quay.ui.shared.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import kotlinx.coroutines.delay
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.title_collapsed
import quay.ui.resources.title_expanded
import quay.ui.shared.pagePadding
import quay.ui.shared.tv.tvRememberFocus
import quay.ui.shared.tv.tvRingShape

/**
 * A preview floats above the last row of the page, so hovering never scrolls the target out from under the mouse.
 * Activating the row opens the same details in the page for touch, keyboard and remote users.
 */
@Composable
internal fun DetailDisclosure(
    title: String,
    summary: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    details: @Composable () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    var dismissed by remember(hovered) { mutableStateOf(false) }
    val preview = showPreview(hovered, enabled = !expanded && !dismissed)
    val content = remember(details) { movableContentOf(details) }
    var reveal by remember { mutableStateOf(false) }

    val shape = RoundedCornerShape(16.dp)
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth().then(revealDetails(reveal) { reveal = false })
            .then(if (focused) Modifier.border(1.dp, colors.primary, shape) else Modifier),
        shape = shape,
        color = if (hovered || expanded) colors.surfaceContainer else colors.surfaceContainerLow,
    ) {
        Column {
            Box {
                DisclosureHeader(
                    title = title,
                    expanded = expanded,
                    summary = summary,
                    modifier = Modifier.onPreviewKeyEvent {
                        if (it.key != Key.Escape || it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        if (!preview && !expanded) return@onPreviewKeyEvent false
                        dismissed = true
                        expanded = false
                        reveal = false
                        true
                    }.tvRememberFocus().tvRingShape(16.dp).clickable(
                        interactionSource = interactions,
                        indication = ripple(enableFocusIndication = false, enableHoverIndication = false),
                        role = Role.Button,
                    ) {
                        dismissed = true
                        expanded = !expanded
                        reveal = expanded
                    },
                )
                if (preview) DetailPreview(interactions, content)
            }
            if (expanded) {
                Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { content() }
            }
        }
    }
}

/**
 * The page scrolls under navigation and the Connect bar. Include their clearance when opening a row,
 * and leave the scroll position alone when the lazy list restores a row that was already open.
 */
@Composable
private fun revealDetails(reveal: Boolean, onReveal: () -> Unit): Modifier {
    val requester = remember { BringIntoViewRequester() }
    val page = pagePadding()
    val density = LocalDensity.current
    var size by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(reveal, onReveal) {
        if (reveal) {
            withFrameNanos { }
            val clearance = with(density) { (page.calculateBottomPadding() + 12.dp).toPx() }
            requester.bringIntoView(Rect(0f, 0f, size.width.toFloat(), size.height + clearance))
            onReveal()
        }
    }
    return Modifier.bringIntoViewRequester(requester).onSizeChanged { size = it }
}

@Composable
private fun DisclosureHeader(
    title: String,
    expanded: Boolean,
    summary: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = quayString(if (expanded) Res.string.title_expanded else Res.string.title_collapsed)
    Row(
        modifier = modifier.fillMaxWidth().semantics { stateDescription = state }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            summary()
        }
        Icon(
            if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            tint = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun showPreview(hovered: Boolean, enabled: Boolean): Boolean {
    var visible by remember(enabled) { mutableStateOf(false) }
    LaunchedEffect(hovered, enabled) {
        if (enabled && hovered) {
            delay(350)
            visible = true
        } else if (visible) {
            // Give the pointer time to cross the gap between the row and its preview.
            delay(120)
            visible = false
        }
    }
    return visible
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailPreview(interactions: MutableInteractionSource, content: @Composable () -> Unit) {
    Popup(popupPositionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above)) {
        Surface(
            modifier = Modifier.width(380.dp).heightIn(max = 360.dp).hoverable(interactions),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = 6.dp,
        ) {
            Box(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) { content() }
        }
    }
}
