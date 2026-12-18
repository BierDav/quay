package quay.ui.shared.restore

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The memory of the page this content is on, or null where nothing is kept (a TV, a test). */
@Suppress("CompositionLocalAllowlist") // Each page's screens find their own page's memory without threading it.
val LocalPageMemory = staticCompositionLocalOf<PageMemory?> { null }

/** How long a page tries to get back to where it was, while what it lists loads. */
private const val SCROLL_RESTORE_TIMEOUT_MS = 10_000L

/** The search typed on this page, which comes back with the page after a restart. */
@Composable
fun rememberPageQuery(): MutableState<String> {
    val memory = LocalPageMemory.current
    val query = rememberSaveable { mutableStateOf(memory?.query.orEmpty()) }
    LaunchedEffect(memory, query.value) { memory?.query = query.value }
    return query
}

/** A [LazyListState] that goes back to where the page was scrolled in the last run, and remembers where it is. */
@Composable
fun rememberPageListState(): LazyListState {
    val state = rememberLazyListState()
    val memory = LocalPageMemory.current ?: return state
    LaunchedEffect(state, memory) {
        memory.keepScroll(
            itemCount = { state.layoutInfo.totalItemsCount },
            scrollTo = { index, offset -> state.scrollToItem(index, offset) },
            interactions = state.interactionSource.interactions,
            settled = state::settledAt,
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
            scrollTo = { index, offset -> state.scrollToItem(index, offset) },
            interactions = state.interactionSource.interactions,
            settled = state::settledAt,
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
            scrollTo = { pixels, _ -> state.scrollTo(pixels) },
            interactions = state.interactionSource.interactions,
            settled = { if (state.isScrollInProgress) null else state.value to 0 },
        )
    }
    return state
}

private fun LazyListState.settledAt(): Pair<Int, Int>? =
    if (isScrollInProgress) null else firstVisibleItemIndex to firstVisibleItemScrollOffset

private fun LazyGridState.settledAt(): Pair<Int, Int>? =
    if (isScrollInProgress) null else firstVisibleItemIndex to firstVisibleItemScrollOffset

/**
 * Takes the page back to [PageMemory.pendingScroll], then keeps the memory up to date with where it [settled]
 * (null while it moves). Until the page is back, what it shows isn't taken for where it stands.
 */
internal suspend fun PageMemory.keepScroll(
    itemCount: () -> Int,
    scrollTo: suspend (index: Int, offset: Int) -> Unit,
    interactions: Flow<Interaction>,
    settled: () -> Pair<Int, Int>?,
) = coroutineScope {
    launch { restoreScroll(itemCount, scrollTo, interactions) }
    snapshotFlow { settled() }.filterNotNull().collect { (index, offset) ->
        if (pendingScroll == null) {
            scrollIndex = index
            scrollOffset = offset
        }
    }
}

/**
 * Scrolls back to [PageMemory.pendingScroll]. A list that is still loading is followed to its end as items come in,
 * which also makes a feed that loads as it scrolls load more, until the place is there, the user drags the page,
 * or [SCROLL_RESTORE_TIMEOUT_MS] passes.
 */
internal suspend fun PageMemory.restoreScroll(
    itemCount: () -> Int,
    scrollTo: suspend (index: Int, offset: Int) -> Unit,
    interactions: Flow<Interaction>,
) {
    val (index, offset) = pendingScroll ?: return
    try {
        withTimeoutOrNull(SCROLL_RESTORE_TIMEOUT_MS) {
            coroutineScope {
                val restoring = launch {
                    var shown = 0
                    while (true) {
                        val count = snapshotFlow { itemCount() }.first { it > shown }
                        if (index < count) {
                            scrollTo(index, offset)
                            break
                        }
                        scrollTo(count - 1, 0)
                        shown = count
                    }
                }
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
