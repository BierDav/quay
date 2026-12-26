package quay.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.flow.takeWhile
import quay.ui.shared.ArtworkImage
import quay.ui.shared.restore.LocalPageMemory
import quay.ui.shared.restore.PageItemKeys
import quay.ui.shared.restore.PageMemory
import quay.ui.shared.restore.pageItems
import quay.ui.shared.tv.tvShowWhole

/** Overscan-safe margins: 5% of a 960 x 540 dp TV screen on each side. */
internal val TvSafeHorizontal = 48.dp
internal val TvSafeVertical = 27.dp

internal val TvCardShape = RoundedCornerShape(10.dp)

/**
 * Remembers which item last had focus on one screen, so the screen can give it focus again when the user comes
 * back to it (or focus a default item the first time).
 */
@Stable
internal class TvFocusMemory(initialKey: String?) {
    /** The key of the item that should take focus as soon as it is composed and laid out. */
    var restoreKey by mutableStateOf(initialKey)

    var focusedKey: String? = null
        private set

    /** Where the focused item is kept across launches, so the page comes back to it after a restart. */
    var page: PageMemory? = null

    fun onFocused(key: String) {
        // A late row and the fallback timer must leave the viewer's new selection alone.
        restoreKey = null
        focusedKey = key
        page?.focus = key
    }

    /** Requests focus for the last focused item, or [fallback] when nothing on the screen had focus yet. */
    fun restore(fallback: String?) {
        restoreKey = focusedKey ?: fallback
    }
}

/**
 * Tracks focus for [key] in [memory] and takes focus when [memory] asks to restore this item. A container whose
 * children track their own keys passes `track = false`, so it is only a restore target and does not hide them.
 */
@Composable
internal fun Modifier.restorableFocus(memory: TvFocusMemory, key: String, track: Boolean = true): Modifier {
    val requester = remember { FocusRequester() }
    val restore = memory.restoreKey
    LaunchedEffect(restore) {
        if (restore != key) return@LaunchedEffect
        // Wait for layout so the request reaches an attached node.
        withFrameNanos {}
        if (memory.restoreKey != key) return@LaunchedEffect
        if (runCatching { requester.requestFocus() }.isSuccess && memory.restoreKey == key) {
            memory.restoreKey = null
        }
    }
    val focusRequester = focusRequester(requester)
    return if (track) focusRequester.onFocusChanged { if (it.hasFocus) memory.onFocused(key) } else focusRequester
}

/**
 * A titled horizontal row. Moving focus into it shows the whole row, title included. With [restoreFocus], focus
 * returns to the last focused card when D-pad moves back into it; without, it lands on the card nearest the one it
 * comes from, so moving up and down through rows keeps to one column.
 * When [focus] requests a card outside the visible range, the row uses [focusKeys] to scroll it into view.
 */
@Composable
internal fun TvShelf(
    title: String?,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    restoreFocus: Boolean = true,
    focus: TvFocusMemory? = null,
    focusKeys: List<String> = emptyList(),
    content: LazyListScope.() -> Unit,
) {
    if (focus != null) ScrollToRestoredFocus(focus, state, focusKeys)
    Column(modifier = modifier.fillMaxWidth().tvShowWhole(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = TvSafeHorizontal),
            )
        }
        LazyRow(
            state = state,
            modifier = Modifier.fillMaxWidth().then(if (restoreFocus) Modifier.focusRestorer() else Modifier),
            contentPadding = PaddingValues(horizontal = TvSafeHorizontal, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

/** Scrolls [state] to the item of [focusKeys] that [memory] waits to focus, unless it is on screen already. */
@Composable
internal fun ScrollToRestoredFocus(memory: TvFocusMemory, state: LazyListState, focusKeys: List<String>) =
    ScrollToRestoredFocus(memory, state, focusKeys) { key -> focusKeys.indexOf(key).takeIf { it >= 0 } }

/** As above for a list that isn't all loaded: [indexOf] finds an item by its key, again whenever [items] change. */
@Composable
internal fun ScrollToRestoredFocus(
    memory: TvFocusMemory,
    state: LazyListState,
    items: Any,
    indexOf: suspend (key: String) -> Int?,
) {
    val restore = memory.restoreKey
    val findIndex by rememberUpdatedState(indexOf)
    LaunchedEffect(state, restore, items) {
        val index = restore?.let { findIndex(it) } ?: return@LaunchedEffect
        // Laid out first, so what the row shows is known.
        withFrameNanos {}
        if (state.layoutInfo.visibleItemsInfo.none { it.index == index }) state.scrollToItem(index)
    }
}

/**
 * A page of rows, which [rows] notes the keys of for [state] ([quay.ui.shared.restore.rememberPageListState]). It
 * scrolls to the row with the item that [focus] waits for: a page the user comes back to starts at the row number it
 * was left at, and rows that load only now move the others down. The row with the item is then off screen, where it
 * isn't composed and can't take focus.
 */
@Composable
internal fun TvRowPage(
    focus: TvFocusMemory,
    rows: PageItemKeys,
    state: LazyListState,
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    ScrollToRestoredRow(focus, rows, state) { focused }
    LazyColumn(
        state = state,
        modifier = modifier.fillMaxSize().onFocusChanged { focused = it.hasFocus },
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = TvSafeVertical),
    ) {
        pageItems(rows, content)
    }
}

/**
 * Scrolls [state] to the row with the item that [memory] waits to focus, unless it shows already, and again whenever
 * [rows] change. After a restart the page's own memory scrolls it back first. Once something on the page has focus
 * ([focused]), it stays where the user is.
 */
@Composable
private fun ScrollToRestoredRow(
    memory: TvFocusMemory,
    rows: PageItemKeys,
    state: LazyListState,
    focused: () -> Boolean,
) {
    val restore = memory.restoreKey
    val page = LocalPageMemory.current
    val pageFocused by rememberUpdatedState(focused)
    LaunchedEffect(state, rows, page, restore) {
        if (restore == null) return@LaunchedEffect
        snapshotFlow { pageFocused() to rows.rowOf(restore).takeUnless { page?.scrollingBack == true } }
            .takeWhile { (moved, _) -> !moved }
            .collect { (_, index) ->
                // Laid out first, so what the page shows is known.
                withFrameNanos {}
                if (index != null && state.layoutInfo.visibleItemsInfo.none { it.index == index }) {
                    state.scrollToItem(index)
                }
            }
    }
}

/** How much a focused card grows. */
private const val FOCUSED_CARD_SCALE = 1.06f

/**
 * The rounded frame of a card, which OK clicks: it scales up and gains a bright border while [focused], as
 * [interaction] says.
 *
 * It grows in a few frames that only redraw its own layer; its border and z-index change at once. Compose for
 * TV's Card animates its scale and z-index on every focus change, some 30 frames for the card that gains focus and the
 * one that loses it, each composing and redrawing the whole screen, which a TV's chip can't keep up with.
 */
@Composable
internal fun TvCardFrame(
    onClick: () -> Unit,
    interaction: MutableInteractionSource,
    focused: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val grow = animateFocusScale(focused, FOCUSED_CARD_SCALE)
    val ring = MaterialTheme.colorScheme.onSurface
    Box(
        modifier
            .zIndex(if (focused) 1f else 0f)
            .graphicsLayer {
                scaleX = grow.value
                scaleY = grow.value
            }
            .clip(TvCardShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
    ) {
        content()
        if (focused) Box(Modifier.matchParentSize().border(3.dp, ring, TvCardShape))
    }
}

/**
 * A 10-foot artwork card: the image in a [TvCardFrame], with its caption underneath. [aspectRatio] is width / height
 * (16:9 for landscape stills, 2:3 for posters).
 */
@Composable
internal fun TvArtworkCard(
    imageUrl: String?,
    title: String,
    onClick: () -> Unit,
    width: Dp,
    aspectRatio: Float,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    progress: Float? = null,
    dimmed: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Column(modifier = modifier.width(width), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TvCardFrame(onClick, interaction, focused, Modifier.fillMaxWidth().aspectRatio(aspectRatio)) {
            Box(Modifier.fillMaxWidth().fillMaxHeight()) {
                TvImage(imageUrl, Modifier.fillMaxWidth().fillMaxHeight())
                if (imageUrl == null) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.Center).padding(12.dp),
                    )
                }
                if (dimmed) Box(Modifier.fillMaxWidth().fillMaxHeight().background(Color.Black.copy(alpha = 0.5f)))
                if (progress != null) {
                    TvProgressBar(progress, Modifier.align(Alignment.BottomCenter).padding(10.dp))
                }
            }
        }
        val captionColor = if (focused) {
            MaterialTheme.colorScheme.onSurface
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = captionColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The empty place of a [TvArtworkCard] that is still loading. It takes no focus, so the D-pad waits for the card. */
@Composable
internal fun TvArtworkPlace(width: Dp, aspectRatio: Float, modifier: Modifier = Modifier) {
    Column(modifier = modifier.width(width), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(aspectRatio)
                .background(MaterialTheme.colorScheme.surfaceVariant, TvCardShape),
        )
        Text("", style = MaterialTheme.typography.labelLarge)
        Text("", style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun TvImage(
    url: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
) {
    if (url == null) {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))
    } else {
        ArtworkImage(
            model = url,
            contentDescription = null,
            contentScale = contentScale,
            alignment = alignment,
            modifier = modifier,
        )
    }
}

@Composable
internal fun TvProgressBar(fraction: Float, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(4.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(Color.White.copy(alpha = 0.3f)),
    ) {
        Box(
            Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .fillMaxHeight()
                .background(Color.White),
        )
    }
}

/**
 * A full-bleed backdrop that fades into the background towards the start and bottom edges; [overImage] shows over the
 * image and under the fades, such as a preview.
 */
@Composable
internal fun TvBackdrop(url: String?, modifier: Modifier = Modifier, overImage: @Composable () -> Unit = {}) {
    val background = MaterialTheme.colorScheme.background
    Box(modifier) {
        TvImage(url, Modifier.fillMaxWidth().fillMaxHeight())
        overImage()
        Box(
            Modifier.fillMaxWidth().fillMaxHeight().background(
                Brush.horizontalGradient(
                    0f to background,
                    0.35f to background.copy(alpha = 0.85f),
                    0.7f to background.copy(alpha = 0.1f),
                    1f to Color.Transparent,
                ),
            ),
        )
        Box(
            Modifier.fillMaxWidth().fillMaxHeight().background(
                Brush.verticalGradient(
                    0f to background.copy(alpha = 0.7f),
                    0.25f to Color.Transparent,
                    0.55f to Color.Transparent,
                    1f to background,
                ),
            ),
        )
    }
}
