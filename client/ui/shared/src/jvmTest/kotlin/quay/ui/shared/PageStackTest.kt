package quay.ui.shared

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PageStackTest {
    @Serializable
    private data class Screen(val name: String) : NavKey

    private class Swipe : NavigationEventInput() {
        fun start() = dispatchOnBackStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))

        fun move(progress: Float) =
            dispatchOnBackProgressed(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = progress))

        fun cancel() = dispatchOnBackCancelled()

        fun complete() = dispatchOnBackCompleted()

        fun startForward() = dispatchOnForwardStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_RIGHT))

        fun moveForward(progress: Float) =
            dispatchOnForwardProgressed(NavigationEvent(swipeEdge = NavigationEvent.EDGE_RIGHT, progress = progress))

        fun cancelForward() = dispatchOnForwardCancelled()

        fun completeForward() = dispatchOnForwardCompleted()
    }

    private val backStack = NavBackStack<NavKey>(Screen("home"))
    private val compositions = mutableMapOf<String, Int>()
    private val forward = ForwardHistory()
    private val swipe = Swipe()

    private fun ComposeUiTest.showStack(
        saveState: Boolean = false,
        page: @Composable (String) -> Unit = {
            Box(Modifier.fillMaxSize().testTag(it))
        },
    ) {
        setContent {
            val owner = rememberNavigationEventDispatcherOwner(parent = null)
            DisposableEffect(owner) {
                owner.navigationEventDispatcher.addInput(swipe)
                onDispose { owner.navigationEventDispatcher.removeInput(swipe) }
            }
            TrackForwardHistory(backStack, forward)
            CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner) {
                MaterialTheme {
                    Box(Modifier.size(400.dp)) {
                        PageStack(
                            backStack = backStack,
                            onBack = { backStack.removeAt(backStack.lastIndex) },
                            forward = forward,
                            entryDecorators = if (saveState) {
                                listOf(rememberSaveableStateHolderNavEntryDecorator())
                            } else {
                                emptyList()
                            },
                            entryProvider = { key ->
                                NavEntry(key) {
                                    val name = (key as Screen).name
                                    // Counts each time the page enters composition, not each time it recomposes.
                                    remember { compositions[name] = (compositions[name] ?: 0) + 1 }
                                    page(name)
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun aSecondClickOnACardOpensItsPageOnce() = runDesktopComposeUiTest {
        // Pages keep their state under their key; the same page twice in a row would claim one key twice.
        showStack(saveState = true)
        openPage(backStack, Screen("title"))
        openPage(backStack, Screen("title"))
        waitForIdle()
        assertEquals(listOf<NavKey>(Screen("home"), Screen("title")), backStack.toList())
        assertEquals(mapOf("home" to 1, "title" to 1), compositions.toMap())
    }

    @Test
    fun aCoveredPageLetsGoOfFocusSoItTakesNoKeys() = runDesktopComposeUiTest {
        var focused = false
        showStack { name ->
            if (name == "home") {
                var text by remember { mutableStateOf("") }
                BasicTextField(text, { text = it }, Modifier.testTag("field").onFocusChanged { focused = it.isFocused })
            } else {
                Box(Modifier.fillMaxSize().testTag(name))
            }
        }
        onNodeWithTag("field").requestFocus()
        waitForIdle()
        assertTrue(focused, "the field on Home has focus")

        backStack.add(Screen("title"))
        waitForIdle()
        assertFalse(focused, "Home's field still holds focus under the title, so keys typed there reach it")
    }

    private fun ComposeUiTest.left(tag: String): Dp = onNodeWithTag(tag).getUnclippedBoundsInRoot().left

    @Test
    fun aSwipeRightAfterOpeningAPagePicksItUpWhereItIs() = runDesktopComposeUiTest {
        showStack()
        mainClock.autoAdvance = false
        backStack.add(Screen("title"))
        mainClock.advanceTimeBy(80)
        val sliding = left("title")
        assertTrue(sliding > 0.dp && sliding < 400.dp, "still sliding in: $sliding")

        swipe.start()
        swipe.move(0.1f)
        mainClock.advanceTimeByFrame()
        val held = left("title")
        assertTrue(held >= sliding, "a back swipe moves the page right from where it was, not $sliding to $held")

        swipe.move(0.5f)
        mainClock.advanceTimeByFrame()
        assertTrue(left("title") > held, "the page follows the fingers")
    }

    @Test
    fun aCalledOffSwipeSlidesThePageHome() = runDesktopComposeUiTest {
        showStack()
        backStack.add(Screen("title"))
        waitForIdle()
        swipe.start()
        swipe.move(0.4f)
        waitForIdle()
        assertEquals(160f, left("title").value, 1f)

        swipe.cancel()
        waitForIdle()
        assertEquals(0f, left("title").value, 0.5f)
        assertEquals(2, backStack.size)
    }

    @Test
    fun aFinishedSwipeGoesBackWithoutTheRevealedPageJumping() = runDesktopComposeUiTest {
        showStack()
        backStack.add(Screen("title"))
        waitForIdle()
        swipe.start()
        swipe.move(0.5f)
        waitForIdle()
        // The page below sits partly aside under the one being moved: halfway back from 30% of the width.
        assertEquals(-60f, left("home").value, 1f)

        swipe.complete()
        waitForIdle()
        assertEquals(listOf<NavKey>(Screen("home")), backStack.toList())
        assertEquals(0f, left("home").value, 0.5f)
    }

    @Test
    fun aPageComingInNeverLeavesItsPlaceToTheLeft() = runDesktopComposeUiTest {
        showStack()
        mainClock.autoAdvance = false
        backStack.add(Screen("title"))
        // The page stops at its place, content and all, so the page below stays covered all along.
        repeat(60) {
            mainClock.advanceTimeByFrame()
            val home = runCatching { left("home") }.getOrNull()
            val title = left("title")
            if (home != null) assertTrue(home <= 0.dp, "the page below never moves right: $home")
            assertTrue(title >= 0.dp, "the page never passes its place: $title")
        }
    }

    @Test
    fun aForwardSwipeBringsTheLastPageBackInUnderTheFingers() = runDesktopComposeUiTest {
        showStack()
        backStack.add(Screen("title"))
        waitForIdle()
        swipe.start()
        swipe.move(0.5f)
        swipe.complete()
        waitForIdle()
        assertTrue(forward.canGoForward)

        swipe.startForward()
        swipe.moveForward(0.3f)
        waitForIdle()
        swipe.moveForward(0.4f)
        waitForIdle()
        // The page comes in from the right, as far as the fingers went, before it joins the back stack.
        assertEquals(240f, left("title").value, 1f)
        assertEquals(1, backStack.size)

        swipe.completeForward()
        waitForIdle()
        assertEquals(listOf<NavKey>(Screen("home"), Screen("title")), backStack.toList())
        assertEquals(0f, left("title").value, 0.5f)
        assertTrue(!forward.canGoForward)
    }

    @Test
    fun aCalledOffForwardSwipeSendsThePageBackOut() = runDesktopComposeUiTest {
        showStack()
        backStack.add(Screen("title"))
        waitForIdle()
        swipe.start()
        swipe.complete()
        waitForIdle()

        swipe.startForward()
        swipe.moveForward(0.2f)
        waitForIdle()
        swipe.moveForward(0.3f)
        waitForIdle()
        swipe.cancelForward()
        waitForIdle()
        assertEquals(listOf<NavKey>(Screen("home")), backStack.toList())
        assertTrue(forward.canGoForward)
        assertTrue(runCatching { left("title") }.isFailure, "the page is gone")
    }

    @Test
    fun aForwardSwipeCatchesThePageTheLastOneSentBackOut() = runDesktopComposeUiTest {
        showStack()
        backStack.add(Screen("title"))
        waitForIdle()
        swipe.start()
        swipe.complete()
        waitForIdle()

        mainClock.autoAdvance = false
        swipe.startForward()
        swipe.moveForward(0.3f)
        mainClock.advanceTimeByFrame()
        swipe.moveForward(0.5f)
        mainClock.advanceTimeByFrame()
        swipe.cancelForward()
        repeat(4) { mainClock.advanceTimeByFrame() }
        val leaving = left("title")
        assertTrue(leaving > 0.dp && leaving < 400.dp, "still sliding back out: $leaving")

        // A second swipe takes the page up where it is, and going through settles it at its place.
        swipe.startForward()
        swipe.moveForward(0.1f)
        mainClock.advanceTimeByFrame()
        val caught = left("title")
        assertTrue(caught <= leaving + 1.dp, "the page doesn't jump back to the edge: $caught after $leaving")
        swipe.moveForward(0.5f)
        mainClock.advanceTimeByFrame()
        swipe.completeForward()
        repeat(60) { mainClock.advanceTimeByFrame() }
        assertEquals(listOf<NavKey>(Screen("home"), Screen("title")), backStack.toList())
        assertEquals(0f, left("title").value, 0.5f)
    }

    @Test
    fun pagesSentBackOneAfterTheOtherKeepTheirOrder() = runDesktopComposeUiTest {
        val colors = mapOf("a" to Color.Green, "b" to Color.Blue, "c" to Color.Red)
        backStack[0] = Screen("a")
        showStack { Box(Modifier.fillMaxSize().background(colors.getValue(it)).testTag(it)) }
        backStack.add(Screen("b"))
        waitForIdle()
        backStack.add(Screen("c"))
        waitForIdle()

        mainClock.autoAdvance = false
        backStack.removeAt(backStack.lastIndex)
        mainClock.advanceTimeByFrame()
        backStack.removeAt(backStack.lastIndex)
        var overlapping = 0
        repeat(40) {
            mainClock.advanceTimeByFrame()
            val c = runCatching { left("c") }.getOrNull() ?: return@repeat
            val b = runCatching { left("b") }.getOrNull() ?: return@repeat
            if (c >= 398.dp) return@repeat
            overlapping++
            // At the right edge both pages are there; the one that left first stays on top until it's gone.
            val edge = onRoot().captureToImage().toPixelMap()[398, 200]
            assertEquals(Color.Red, edge, "b ($b) draws over c ($c) at the right edge")
        }
        assertTrue(overlapping > 3, "c and b were both on screen for $overlapping frames")
    }

    @Test
    fun aBackSwipeNeverBuildsThePageBelowAgain() = runDesktopComposeUiTest {
        showStack()
        backStack.add(Screen("title"))
        waitForIdle()
        // Covered by the title, Home stays composed but out of sight.
        assertTrue(onNodeWithTag("home").fetchSemanticsNode().layoutInfo.isPlaced.not(), "a covered page isn't placed")

        mainClock.autoAdvance = false
        swipe.start()
        for (step in 1..30) {
            swipe.move(step / 40f)
            mainClock.advanceTimeByFrame()
        }
        swipe.cancel()
        repeat(60) { mainClock.advanceTimeByFrame() }
        swipe.start()
        swipe.move(0.6f)
        mainClock.advanceTimeByFrame()
        swipe.complete()
        repeat(60) { mainClock.advanceTimeByFrame() }

        assertEquals(listOf<NavKey>(Screen("home")), backStack.toList())
        assertEquals(mapOf("home" to 1, "title" to 1), compositions.toMap())
    }
}
