package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.launch
import quay.ui.shared.ArtworkImage
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.TvLayer
import quay.ui.shared.tv.tvMenuItem
import quay.ui.shared.tv.tvRememberFocus
import quay.ui.shared.tv.tvRingAround
import kotlin.math.roundToInt

/** Windows at least this wide show a card's actions as a menu at the pointer; narrower ones as a bottom sheet. */
private val MENU_MIN_WINDOW_WIDTH = 600.dp

/** One secondary action of a card; [startsGroup] puts a divider before it. */
@Immutable
internal data class CardAction(
    val label: String,
    val icon: ImageVector,
    val startsGroup: Boolean = false,
    val onClick: () -> Unit,
)

/** The card's artwork, title and subtitle, which head its bottom sheet and its menu. */
@Immutable
internal data class CardMenuHeader(
    val title: String,
    val subtitle: String? = null,
    val artworkUrl: String? = null,
    val artworkAspectRatio: Float = 16f / 9f,
    val placeholder: Boolean = false,
)

/** A card's secondary actions and what heads them. */
@Immutable
internal data class CardMenuContent(val header: CardMenuHeader, val actions: List<CardAction>)

/** Whether a card's actions are open, and where in the card the menu opens: the pointer, or its centre. */
@Stable
internal class CardMenuState {
    var anchor by mutableStateOf<Offset?>(null)
        private set

    /** Where the last pointer went down in the card: a long-press opens the menu there. */
    internal var lastDown = Offset.Zero
    internal var size = IntSize.Zero
    internal val card = FocusRequester()

    fun open(at: Offset) {
        anchor = at
    }

    fun openAtLastDown() = open(lastDown)

    fun openFromKeyboard() = open(Offset(size.width / 2f, size.height / 2f))

    fun close() {
        anchor = null
    }
}

@Composable
internal fun rememberCardMenuState(): CardMenuState = remember { CardMenuState() }

/**
 * Opens [state] on a secondary click at the pointer (consumed, so it neither clicks the card nor reaches the
 * browser) and on the keyboard's context-menu key or Shift+F10 while the card has focus. Long-press opens it
 * through the card's click handling, at [CardMenuState.lastDown].
 */
internal fun Modifier.cardMenuTrigger(state: CardMenuState): Modifier = onSizeChanged { state.size = it }
    .pointerInput(state) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull()?.takeIf { event.type == PointerEventType.Press }
                if (change != null) {
                    state.lastDown = change.position
                    if (event.buttons.isSecondaryPressed) {
                        change.consume()
                        state.open(change.position)
                    }
                }
            }
        }
    }
    .focusRequester(state.card)
    .onKeyEvent { event ->
        val menuKey = event.key == Key.Menu || (event.key == Key.F10 && event.isShiftPressed)
        if (menuKey && event.type == KeyEventType.KeyDown) {
            state.openFromKeyboard()
            true
        } else {
            false
        }
    }

/** Offers [actions] to screen readers and other accessibility services as the card's custom actions. */
internal fun Modifier.cardMenuSemantics(actions: List<CardAction>): Modifier = if (actions.isEmpty()) {
    this
} else {
    semantics {
        customActions = actions.map { action ->
            CustomAccessibilityAction(action.label) {
                action.onClick()
                true
            }
        }
    }
}

/**
 * A media card that clicks as one target and opens [menu]'s actions on right-click, long-press or the keyboard's
 * menu key: a menu at the pointer in wide windows, a bottom sheet in narrow ones, on every platform.
 */
@Composable
internal fun MediaCard(
    motion: CardMotion,
    onClick: () -> Unit,
    menu: CardMenuContent?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val state = rememberCardMenuState()
    val actions = menu?.actions.orEmpty()
    Box(
        modifier = modifier
            .tvRememberFocus()
            .tvRingAround(motion.ring)
            .mediaCardClickable(motion, enabled, state.takeIf { actions.isNotEmpty() }, onClick)
            .cardMenuSemantics(actions),
    ) {
        content()
        menu?.let { CardMenu(state, it) }
    }
}

/**
 * Clicks a surface that is not a [MediaCard], such as the Home hero, and opens [menu] on right-click, long-press
 * or the keyboard's menu key, offering its actions to accessibility services too.
 */
internal fun Modifier.clickableWithMenu(
    state: CardMenuState,
    menu: CardMenuContent,
    interactionSource: MutableInteractionSource,
    onClick: () -> Unit,
): Modifier {
    val hasMenu = menu.actions.isNotEmpty()
    return then(if (hasMenu) Modifier.cardMenuTrigger(state) else Modifier)
        .combinedClickable(
            interactionSource,
            indication = null,
            onLongClick = if (hasMenu) state::openAtLastDown else null,
            onClick = onClick,
        )
        .cardMenuSemantics(menu.actions)
}

/**
 * The actions of [menu] while [state] is open: a menu at its anchor when the window is wide, else a sheet.
 * Nothing without actions.
 */
@Composable
internal fun BoxScope.CardMenu(state: CardMenuState, menu: CardMenuContent) {
    if (menu.actions.isEmpty()) return
    // A TV remote's Back arrives as a back event rather than the Escape the menu closes on: it closes the menu too.
    val back = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(back, isBackEnabled = state.anchor != null, onBackCompleted = state::close)
    val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    if (windowWidth >= MENU_MIN_WINDOW_WIDTH) {
        CardDropdownMenu(state, menu)
    } else {
        state.anchor?.let { CardMenuSheet(state, menu) }
    }
}

/**
 * Ends the card's own part in the long press that opened the menu. The menu has the keys from then on, so the card
 * would never hear that OK is up again, and take the next press for the rest of this one. Losing focus makes it forget.
 */
@Composable
private fun ForgetHeldKey(state: CardMenuState) {
    val focusManager = LocalFocusManager.current
    val open = state.anchor != null
    LaunchedEffect(open) {
        if (open) {
            focusManager.clearFocus(force = true)
            state.card.requestFocus()
        }
    }
}

@Composable
private fun CardDropdownMenu(state: CardMenuState, menu: CardMenuContent) {
    // Keep the last anchor while the menu animates out after closing.
    var lastAnchor by remember { mutableStateOf(Offset.Zero) }
    state.anchor?.let { lastAnchor = it }
    if (LocalTvMode.current) ForgetHeldKey(state)
    // The anchor is a pointer position, measured from the card's left edge in every layout direction. The box it
    // offsets starts at the card's start edge, which is its right edge in right-to-left layouts, so measure from there.
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Box(
        Modifier.offset {
            val x = lastAnchor.x.roundToInt()
            IntOffset(if (rtl) state.size.width - x else x, lastAnchor.y.roundToInt())
        },
    ) {
        TvLayer { layer ->
            DropdownMenu(
                expanded = state.anchor != null,
                onDismissRequest = state::close,
                shape = RoundedCornerShape(16.dp),
                modifier = layer.widthIn(min = 220.dp).testTag("card-menu"),
            ) {
                Text(
                    text = menu.header.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 280.dp),
                )
                menu.actions.forEachIndexed { index, action ->
                    if (action.startsGroup) HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    DropdownMenuItem(
                        text = { Text(action.label) },
                        leadingIcon = { Icon(action.icon, contentDescription = null) },
                        onClick = {
                            state.close()
                            action.onClick()
                        },
                        modifier = Modifier.tvMenuItem(start = index == 0),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardMenuSheet(state: CardMenuState, menu: CardMenuContent) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismissRequest = state::close, sheetState = sheetState) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 8.dp).testTag("card-menu-sheet")) {
            CardMenuSheetHeader(menu.header)
            HorizontalDivider(Modifier.padding(top = 12.dp, bottom = 4.dp))
            for (action in menu.actions) {
                if (action.startsGroup) HorizontalDivider(Modifier.padding(vertical = 4.dp, horizontal = 16.dp))
                ListItem(
                    headlineContent = { Text(action.label) },
                    leadingContent = { Icon(action.icon, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable {
                        action.onClick()
                        scope.launch { sheetState.hide() }.invokeOnCompletion { state.close() }
                    },
                )
            }
        }
    }
}

@Composable
private fun CardMenuSheetHeader(header: CardMenuHeader) {
    Row(
        modifier = Modifier.padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        val shape = RoundedCornerShape(12.dp)
        ArtworkImage(
            model = header.artworkUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.width(if (header.artworkAspectRatio < 1f) 56.dp else 128.dp)
                .aspectRatio(header.artworkAspectRatio)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .episodePlaceholder(header.placeholder),
        )
        Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = header.title,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            header.subtitle?.let { subtitle ->
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
