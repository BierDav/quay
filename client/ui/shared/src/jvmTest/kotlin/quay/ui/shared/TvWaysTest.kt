package quay.ui.shared

import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import quay.api.QuayApiClient
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Where a TV's remote leads, on the pages and in the menus and dialogs over them, and that it can be seen there. */
@OptIn(ExperimentalTestApi::class)
class TvWaysTest : TvAppTest() {
    @Test
    fun `Down from a title's button goes to the first action, and never to the rail`() = tvTest(WIDTH) {
        openTitle()
        press(Key.DirectionDown)
        assertEquals("Watchlist", focusedLabel())
        press(Key.DirectionUp)
        assertEquals(watchBounds(), focusedBounds(), "Up goes back to the button")
        assertStaysInPage()
    }

    @Test
    fun `Down from Home's last row stays there`() = tvTest(WIDTH) { assertStaysInPage() }

    @Test
    fun `Down leaves the search field when there is nothing else on the page`() {
        val online = platform
        var answer: suspend () -> Unit = {}
        platform = object : QuayPlatformBridge by online {
            override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T {
                answer()
                return online.withApi(block)
            }
        }
        tvTest(WIDTH) {
            val answers = mapOf<String, suspend () -> Unit>(
                "nothing found" to { error("offline") },
                "still loading" to { awaitCancellation() },
            )
            for ((what, then) in answers) {
                answer = then
                openFromRail("Home")
                openFromRail("Search")
                waitUntil("the field has focus", TIMEOUT_MS) { inField() }
                onNode(hasSetTextAction()).performTextInput("zzzz")
                mainClock.advanceTimeBy(1_000)
                waitForIdle()
                press(Key.DirectionRight)
                press(Key.DirectionLeft)
                assertTrue(inField(), "$what: Left and Right move the cursor")
                press(Key.DirectionUp)
                assertTrue(inField(), "$what: all of the rail is further down than the field")
                press(Key.DirectionDown)
                assertTrue(focusedLabel() in Rail, "$what: Down leads to '${focusedLabel()}'")
            }
        }
    }

    @Test
    fun `Down from the settings' last text field stays there`() = tvTest(WIDTH) {
        openFromRail("Account")
        waitUntil("Account is open", TIMEOUT_MS) { focusedLabel() !in Rail }
        pressUntil(Key.DirectionUp, "Settings")
        press(Key.Enter)
        waitUntil("the settings are open", TIMEOUT_MS) { focusedLabel() !in setOf("Settings", "") }
        pressUntil(Key.DirectionDown) { inField() }
        assertStaysInPage()
        assertTrue(inField(), "the last item is a text field")
    }

    @Test
    fun `Down from Back leads into the page`() = tvTest(WIDTH) {
        openTitle()
        pressUntil(Key.DirectionUp, "Back")
        press(Key.DirectionDown)
        assertEquals("Trailer", focusedLabel())
        press(Key.DirectionDown)
        assertEquals(watchBounds(), focusedBounds())
    }

    @Test
    fun `Down from Back reaches the actions of a title without a video`() {
        addTitles("Film", 3, year = 2028)
        tvTest(WIDTH) {
            pressUntil(Key.DirectionDown, "Your library")
            press(Key.DirectionDown)
            press(Key.Enter)
            waitUntil("the title is open", TIMEOUT_MS) { focusedLabel() == "Back" }
            waitForIdle()
            press(Key.DirectionDown)
            assertEquals("Trailer", focusedLabel())
            press(Key.DirectionDown)
            assertEquals("Watchlist", focusedLabel())
            press(Key.DirectionRight)
            assertEquals("Like", focusedLabel())
        }
    }

    @Test
    fun `the season menu shows where the remote is, and Back closes it`() {
        runBlocking {
            store.powerSync.execute(
                "INSERT INTO seasons (id, title_id, number, name, overview, created_at, updated_at) " +
                    "VALUES ('season-2', '$SHOW', 2, '{}', '{}', '$TS', '$TS')",
            )
            store.powerSync.execute("UPDATE episodes SET season_id = 'season-2' WHERE number > 4")
        }
        tvTest(WIDTH) {
            openTitle()
            pressUntil(Key.DirectionDown, "Season 1")
            val button = focusedBounds()
            press(Key.Enter)
            assertEquals("Season 1", focusedLabel(), "the menu starts at the season that shows")
            assertTrue(focusedBounds() != button, "in the menu")
            capture("tv-menu")
            assertRing()
            press(Key.DirectionDown)
            assertEquals("Season 2", focusedLabel())
            assertRing()
            press(Key.DirectionDown)
            press(Key.DirectionRight)
            assertEquals("Season 2", focusedLabel(), "the remote stays in the menu")
            back()
            assertEquals(button, focusedBounds(), "Back closes the menu and stays on the page")
            assertRing()
            press(Key.Enter)
            press(Key.DirectionDown)
            press(Key.Enter)
            assertEquals("Season 2", focusedLabel())
            assertEquals(button?.topLeft, focusedBounds()?.topLeft, "the season is picked")
        }
    }

    @Test
    fun `a menu taller than the screen scrolls with the remote`() {
        runBlocking {
            for (number in 2..SEASONS) {
                store.powerSync.execute(
                    "INSERT INTO seasons (id, title_id, number, name, overview, created_at, updated_at) " +
                        "VALUES ('season-$number', '$SHOW', $number, '{}', '{}', '$TS', '$TS')",
                )
                store.powerSync.execute(
                    "INSERT INTO episodes (id, season_id, title_id, number, name, overview, created_at, updated_at) " +
                        "VALUES ('episode-$number-1', 'season-$number', '$SHOW', 1, '{}', '{}', '$TS', '$TS')",
                )
            }
        }
        tvTest(WIDTH) {
            openTitle()
            pressUntil(Key.DirectionDown, "Season 1")
            press(Key.Enter)
            for (number in 1..SEASONS) {
                assertEquals("Season $number", focusedLabel())
                val item = checkNotNull(focusedBounds())
                assertTrue(item.top >= 0 && item.bottom <= WIDTH * 9 / 16, "season $number is in sight: $item")
                press(Key.DirectionDown)
            }
            assertRing()
            press(Key.Enter)
            assertEquals("Season $SEASONS", focusedLabel())
            press(Key.Enter)
            assertEquals("Season $SEASONS", focusedLabel(), "the menu starts at the season that shows")
            assertRing()
            capture("tv-menu-long")
        }
    }

    @Test
    fun `a dialog starts at its harmless button and shows where the remote is`() {
        val calls = mutableListOf<String>()
        val ada = ProfileChoice(PROFILE, "Ada", "https://quay.test")
        val actions = object : ProfileActions {
            override fun pick(profile: ProfileChoice) = Unit
            override fun add() = Unit
            override fun setDefault(profile: ProfileChoice?) = Unit
            override fun signOut(profile: ProfileChoice) {
                calls += profile.name
            }
        }
        tvTest(WIDTH, DeviceProfiles(listOf(ada), actions)) {
            openFromRail("Account")
            waitUntil("Account is open", TIMEOUT_MS) { focusedLabel() !in Rail }
            pressUntil(Key.DirectionUp, "Settings")
            press(Key.Enter)
            waitUntil("the settings are open", TIMEOUT_MS) { shows("Add profile") }
            pressUntil(Key.DirectionDown, "Sign out")
            val button = focusedBounds()
            press(Key.Enter)
            assertEquals("Cancel", focusedLabel())
            capture("tv-dialog")
            assertRing()
            press(Key.DirectionRight)
            assertEquals("Sign out", focusedLabel())
            assertRing()
            press(Key.DirectionDown)
            press(Key.DirectionRight)
            assertEquals("Sign out", focusedLabel(), "the remote stays in the dialog")
            back()
            assertEquals(button, focusedBounds(), "Back closes the dialog and stays on the page")
            press(Key.Enter)
            press(Key.DirectionRight)
            press(Key.Enter)
            assertEquals(listOf("Ada"), calls)
        }
    }

    @Test
    fun `a card's menu starts at its first action`() = tvTest(WIDTH) {
        press(Key.DirectionDown)
        val card = focusedBounds()
        press(Key.Menu)
        assertTrue(focusedBounds() != card && focusedLabel().isNotEmpty(), "in the menu: ${focusedLabel()}")
        capture("tv-card-menu")
        assertRing()
        back()
        assertEquals(card, focusedBounds())
    }

    @Test
    fun `holding OK opens a card's menu, and letting go picks nothing`() = holdOpensMenu(Key.Enter)

    @Test
    fun `so does holding Space, on a keyboard`() = holdOpensMenu(Key.Spacebar)

    private fun holdOpensMenu(ok: Key) = tvTest(WIDTH) {
        press(Key.DirectionDown)
        val card = focusedBounds()
        onAllNodes(isRoot()).onFirst().performKeyInput {
            keyDown(ok)
            advanceEventTime(1_500)
            keyUp(ok)
        }
        waitForIdle()
        assertTrue(focusedBounds() != card, "the menu is still open")
        val first = focusedLabel()
        press(Key.DirectionDown)
        assertTrue(focusedLabel() != first)
        press(Key.DirectionUp)
        assertEquals(first, focusedLabel())
        back()
        assertEquals(card, focusedBounds())
        press(ok)
        waitUntil("the next OK opens the title", TIMEOUT_MS) { atTitle() }
    }

    private fun ComposeUiTest.openFromRail(page: String) {
        pressUntil(Key.DirectionLeft) { it in Rail }
        pressUntil(Key.DirectionUp, "Home")
        pressUntil(Key.DirectionDown, page)
        press(Key.Enter)
    }

    private fun ComposeUiTest.inField() =
        onAllNodes(hasSetTextAction() and isFocused()).fetchSemanticsNodes().isNotEmpty()

    /** Down to the end of the page: the last item keeps the focus. */
    private fun ComposeUiTest.assertStaysInPage() {
        val way = mutableListOf(focusedLabel())
        repeat(MAX_KEYS) {
            press(Key.DirectionDown)
            way += focusedLabel()
        }
        assertTrue(way.none { it in Rail }, "Down leads to the rail: $way")
        assertEquals(1, way.takeLast(3).distinct().size, "it has come to the end: $way")
        // Not all of the screen, which has the focus where nothing else can.
        assertTrue(checkNotNull(focusedBounds()).height < WIDTH * 9 / 32, "an item has focus: ${focusedBounds()}")
    }

    /** The white ring is at the focused item on all four sides, around it or, where that has no room, just inside. */
    private fun ComposeUiTest.assertRing() {
        val item = checkNotNull(focusedBounds())
        fun ring(): List<Boolean> {
            val pixels = (this as SkikoComposeUiTest).captureToImage().toPixelMap()
            fun bright(x: Float, y: Float) = x.toInt() in 0 until pixels.width && y.toInt() in 0 until pixels.height &&
                pixels[x.toInt(), y.toInt()].luminance() > 0.8f
            // Off the middle, where a text can be.
            val x = item.left + item.width * 0.85f
            return listOf(
                (-REACH..REACH).any { bright(item.left + it, item.center.y) },
                (-REACH..REACH).any { bright(x, item.top + it) },
                (-REACH..REACH).any { bright(item.right + it, item.center.y) },
                (-REACH..REACH).any { bright(x, item.bottom + it) },
            )
        }
        runCatching { waitUntil(timeoutMillis = RING_MS) { ring().all { it } } }
        assertEquals(List(4) { true }, ring(), "the ring left, above, right and below ${focusedLabel()}, $item")
    }

    private companion object {
        const val SEASONS = 20
        const val REACH = 9
        const val RING_MS = 3_000L
    }
}
