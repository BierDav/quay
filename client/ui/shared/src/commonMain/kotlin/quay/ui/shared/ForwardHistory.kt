package quay.ui.shared

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshotFlow
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey

/**
 * The screens the user went back from, newest last, so a host with a forward gesture (the desktop trackpad's
 * swipe to the left) can open them again, like a browser. Opening any other screen forgets them.
 */
@Stable
class ForwardHistory {
    internal val routes = mutableStateListOf<NavKey>()
    internal var open: (NavKey) -> Unit = {}

    /** Pages taken off the stack because what they show is gone, not by going back: going forward can't reopen them. */
    internal val dropped = mutableSetOf<NavKey>()

    val canGoForward: Boolean get() = routes.isNotEmpty()

    /** The screen going forward opens. */
    internal val next: NavKey? get() = routes.lastOrNull()

    fun goForward() {
        routes.lastOrNull()?.let(open)
    }

    /** [pages] are about to leave the stack because what they show is gone; going forward won't offer them. */
    internal fun forget(pages: Collection<NavKey>) {
        dropped += pages
        routes.removeAll(pages.toSet())
    }
}

/** Keeps [history] in step with [backStack]: what a pop removes can come back, a new screen clears it. */
@Composable
internal fun TrackForwardHistory(backStack: NavBackStack<NavKey>, history: ForwardHistory) {
    LaunchedEffect(backStack, history) {
        history.open = { openPage(backStack, it) }
        var previous = backStack.toList()
        snapshotFlow { backStack.toList() }.collect { now ->
            val popped = now.size < previous.size && previous.subList(0, now.size) == now
            val pushed = now.size == previous.size + 1 && now.subList(0, previous.size) == previous
            when {
                popped -> {
                    val gone = previous.subList(now.size, previous.size).asReversed()
                    history.routes.addAll(gone.filterNot { it in history.dropped })
                    history.dropped.removeAll(gone.toSet())
                }

                pushed && history.routes.lastOrNull() == now.last() -> history.routes.removeAt(history.routes.lastIndex)

                now != previous -> history.routes.clear()
            }
            // A page opened again is no longer one that was dropped.
            if (pushed) history.dropped.remove(now.last())
            previous = now
        }
    }
}
