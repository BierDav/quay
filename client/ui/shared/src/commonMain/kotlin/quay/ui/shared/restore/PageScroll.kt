package quay.ui.shared.restore

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The memory of the page this content is on, or null where nothing is kept (a test, a screen of its own). */
@Suppress("CompositionLocalAllowlist") // Each page's screens find their own page's memory without threading it.
val LocalPageMemory = staticCompositionLocalOf<PageMemory?> { null }

/** How long a page tries to get back to where it was, while what it lists loads. */
private const val SCROLL_RESTORE_TIMEOUT_MS = 10_000L

/**
 * How long a list that has the saved index, but not the saved item there, has to stay unchanged before the page
 * settles for the index: rows that load or move in (Home's shelves replacing their placeholders) come in sooner.
 */
internal const val SCROLL_KEY_SETTLE_MS = 1_500L

/** Where a page stands: its first visible item, how far into it, and that item's key if it has a stable one. */
internal data class ScrollPosition(val index: Int, val offset: Int, val key: String? = null)

/** One item a list shows: its index and its stable key ([scrollKeyOf]), if any. */
internal typealias VisibleItem = Pair<Int, String?>

/**
 * A key that names the same item in the next run: the strings and numbers screens key their rows with. Compose's
 * default keys stand for an index, which [ScrollPosition.index] already holds.
 */
internal fun scrollKeyOf(key: Any?): String? = when (key) {
    is String -> "s:$key"
    is Int, is Long -> "n:$key"
    else -> null
}

/** The search typed on this page, which comes back with the page after a restart. */
@Composable
fun rememberPageQuery(): MutableState<String> {
    val memory = LocalPageMemory.current
    val query = rememberSaveable { mutableStateOf(memory?.query.orEmpty()) }
    LaunchedEffect(memory, query.value) { memory?.query = query.value }
    return query
}

/**
 * The season picked on this page, which comes back with the page after a restart: null until one is picked.
 * [titleId] keeps one title's pick from another's where a page shows several in turn.
 */
@Composable
fun rememberPageSeason(titleId: String): MutableState<Int?> {
    val memory = LocalPageMemory.current
    val season = rememberSaveable(titleId) { mutableStateOf(memory?.season) }
    LaunchedEffect(memory, season.value) { memory?.season = season.value }
    return season
}

/**
 * The keys a page's list gives its items, in order, as the list builds them ([pageItems]): with them, the row the
 * last run left the page at is found by its key even off screen, as when new shelves load in above it.
 */
class PageItemKeys {
    /** Snapshot state, so a page waiting for its row sees it turn up off screen ([restoreScroll]). */
    internal var keys: List<String?> by mutableStateOf(emptyList())

    internal fun indexOf(key: String): Int? = keys.indexOf(key).takeIf { it >= 0 }

    /** Where the row is that holds [item], a key that starts with its row's: "library:7" is in "library". */
    fun rowOf(item: String): Int? {
        val saved = scrollKeyOf(item) ?: return null
        return keys.indexOfFirst { it != null && (saved == it || saved.startsWith("$it:")) }.takeIf { it >= 0 }
    }
}

/** Builds the list's items with [content], noting their keys in [keys] for [rememberPageListState]. */
fun LazyListScope.pageItems(keys: PageItemKeys, content: LazyListScope.() -> Unit) {
    val noting = KeyNotingScope(this)
    noting.content()
    keys.keys = noting.keys
}

/** Passes every item on to [scope], noting its key. */
private class KeyNotingScope(private val scope: LazyListScope) : LazyListScope by scope {
    val keys = mutableListOf<String?>()

    override fun item(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) {
        keys += scrollKeyOf(key)
        scope.item(key, contentType, content)
    }

    override fun items(
        count: Int,
        key: ((index: Int) -> Any)?,
        contentType: (index: Int) -> Any?,
        itemContent: @Composable LazyItemScope.(index: Int) -> Unit,
    ) {
        repeat(count) { keys += scrollKeyOf(key?.invoke(it)) }
        scope.items(count, key, contentType, itemContent)
    }

    override fun stickyHeader(key: Any?, contentType: Any?, content: @Composable LazyItemScope.(Int) -> Unit) {
        keys += scrollKeyOf(key)
        scope.stickyHeader(key, contentType, content)
    }
}

/**
 * A [LazyListState] that goes back to where the page was scrolled in the last run, and remembers where it is. With
 * [itemKeys], which the list fills ([pageItems]), it finds the row it was at by its key wherever it moved.
 */
@Composable
fun rememberPageListState(itemKeys: PageItemKeys? = null): LazyListState {
    val state = rememberLazyListState()
    val memory = LocalPageMemory.current ?: return state
    LaunchedEffect(state, memory, itemKeys) {
        memory.keepScroll(
            itemCount = { state.layoutInfo.totalItemsCount },
            visibleItems = { state.layoutInfo.visibleItemsInfo.map { it.index to scrollKeyOf(it.key) } },
            indexOfKey = { key -> itemKeys?.indexOf(key) },
            scrollTo = { index, offset -> state.scrollToItem(index, offset) },
            interactions = state.interactionSource.interactions,
            settled = {
                if (state.isScrollInProgress) {
                    null
                } else {
                    val first = state.firstVisibleItemIndex
                    val key = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == first }?.key
                    ScrollPosition(first, state.firstVisibleItemScrollOffset, scrollKeyOf(key))
                }
            },
        )
    }
    return state
}

/** A [LazyGridState] that goes back to where the page was scrolled in the last run, and remembers where it is. */
@Composable
fun rememberPageGridState(): LazyGridState {
    val state = rememberLazyGridState()
    val memory = LocalPageMemory.current ?: return state
    LaunchedEffect(state, memory) {
        memory.keepScroll(
            itemCount = { state.layoutInfo.totalItemsCount },
            visibleItems = { state.layoutInfo.visibleItemsInfo.map { it.index to scrollKeyOf(it.key) } },
            scrollTo = { index, offset -> state.scrollToItem(index, offset) },
            interactions = state.interactionSource.interactions,
            settled = {
                if (state.isScrollInProgress) {
                    null
                } else {
                    val first = state.firstVisibleItemIndex
                    val key = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == first }?.key
                    ScrollPosition(first, state.firstVisibleItemScrollOffset, scrollKeyOf(key))
                }
            },
        )
    }
    return state
}

/** A [ScrollState] that goes back to where the page was scrolled in the last run, and remembers where it is. */
@Composable
fun rememberPageScrollState(): ScrollState {
    val state = rememberScrollState()
    val memory = LocalPageMemory.current ?: return state
    LaunchedEffect(state, memory) {
        memory.keepScroll(
            // Pixels, counted like items: any value up to the end is there to scroll to once laid out.
            itemCount = { if (state.maxValue == Int.MAX_VALUE) 0 else state.maxValue + 1 },
            visibleItems = { emptyList() },
            scrollTo = { pixels, _ -> state.scrollTo(pixels) },
            interactions = state.interactionSource.interactions,
            settled = { if (state.isScrollInProgress) null else ScrollPosition(state.value, 0) },
        )
    }
    return state
}

/**
 * Takes the page back to [PageMemory.pendingScroll], then keeps the memory up to date with where it [settled]
 * (null while it moves). Until the page is back, what it shows isn't taken for where it stands.
 */
internal suspend fun PageMemory.keepScroll(
    itemCount: () -> Int,
    visibleItems: () -> List<VisibleItem>,
    scrollTo: suspend (index: Int, offset: Int) -> Unit,
    interactions: Flow<Interaction>,
    settled: () -> ScrollPosition?,
    indexOfKey: (key: String) -> Int? = { null },
) = coroutineScope {
    launch { restoreScroll(itemCount, visibleItems, scrollTo, interactions, indexOfKey) }
    snapshotFlow { settled() }.filterNotNull().collect { position ->
        if (pendingScroll == null) {
            scrollIndex = position.index
            scrollOffset = position.offset
            scrollKey = position.key
        }
    }
}

/**
 * Scrolls back to [PageMemory.pendingScroll]: to the item with its key once the list shows it or has it
 * ([indexOfKey], from the list's items), or else to its index. A list that is still loading is followed to its end
 * as items come in, which also makes a feed that loads as it scrolls load more. Where the index is there but holds
 * another item (a placeholder, or a row that moved), the page waits for the list to change and looks again, and
 * settles for the index once the list stays put for [SCROLL_KEY_SETTLE_MS]. It stops once the place is found, the
 * user drags the page, or [SCROLL_RESTORE_TIMEOUT_MS] passes.
 */
internal suspend fun PageMemory.restoreScroll(
    itemCount: () -> Int,
    visibleItems: () -> List<VisibleItem>,
    scrollTo: suspend (index: Int, offset: Int) -> Unit,
    interactions: Flow<Interaction>,
    indexOfKey: (key: String) -> Int? = { null },
) {
    val target = pendingScroll ?: return
    try {
        withTimeoutOrNull(SCROLL_RESTORE_TIMEOUT_MS) {
            coroutineScope {
                val restoring = launch { seek(target, itemCount, visibleItems, indexOfKey, scrollTo) }
                val user = launch {
                    interactions.first { it is DragInteraction.Start }
                    restoring.cancel()
                }
                restoring.join()
                user.cancel()
            }
        }
    } finally {
        pendingScroll = null
    }
}

private suspend fun seek(
    target: ScrollPosition,
    itemCount: () -> Int,
    visibleItems: () -> List<VisibleItem>,
    indexOfKey: (key: String) -> Int?,
    scrollTo: suspend (index: Int, offset: Int) -> Unit,
) {
    var shown = 0
    while (true) {
        val count = snapshotFlow { itemCount() }.first { it > shown }
        val found = target.key?.let { key ->
            visibleItems().firstOrNull { it.second == key }?.first ?: indexOfKey(key)?.takeIf { it < count }
        }
        if (found != null) {
            scrollTo(found, target.offset)
            return
        }
        if (target.index >= count) {
            // Not loaded that far yet: follow the list to its end, which makes a feed load its next page.
            scrollTo(count - 1, 0)
            shown = count
            continue
        }
        scrollTo(target.index, target.offset)
        val here = visibleItems()
        if (target.key == null || here.any { it.second == target.key }) {
            here.firstOrNull { it.second == target.key }?.let { (index, _) ->
                if (index != target.index) scrollTo(index, target.offset)
            }
            return
        }
        // The index is there but holds another item: wait for the list to change, or settle for the index. The row
        // can also turn up off screen, in place of another, which changes neither the count nor what shows.
        val before = Triple(count, here, indexOfKey(target.key))
        withTimeoutOrNull(SCROLL_KEY_SETTLE_MS) {
            snapshotFlow { Triple(itemCount(), visibleItems(), indexOfKey(target.key)) }.first { it != before }
        } ?: return
        shown = 0
    }
}
