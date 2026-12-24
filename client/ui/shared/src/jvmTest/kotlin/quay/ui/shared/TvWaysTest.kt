package quay.ui.shared

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performKeyInput
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.tv.TV_WIDTH_DP
import java.io.File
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
            pressUntil(Key.DirectionLeft, "Account")
            press(Key.Enter)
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
    fun `holding OK opens a card's menu, and letting go picks nothing`() = tvTest(WIDTH) {
        press(Key.DirectionDown)
        val card = focusedBounds()
        onAllNodes(isRoot()).onFirst().performKeyInput {
            keyDown(Key.Enter)
            advanceEventTime(1_500)
            keyUp(Key.Enter)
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
        press(Key.Enter)
        waitUntil("the next OK opens the title", TIMEOUT_MS) { atTitle() }
    }

    @Test
    fun `a row at its start stays there when newer titles come in`() = tvTest(WIDTH) {
        val left = checkNotNull(
            run {
                press(Key.DirectionDown)
                focusedBounds()
            },
        ).left
        pressUntil(Key.DirectionDown, "Your library")
        press(Key.DirectionUp)
        addTitles("New", 12)
        waitUntil("the newest title is there", TIMEOUT_MS) { shows("New 12") || shows("New 1") }
        waitForIdle()
        capture("tv-row-newer")
        assertEquals(left, boundsOf("New 12")?.left, "the newest title is the row's first")
        // With the remote in the row, the card it is on is what has to stay in sight.
        pressUntil(Key.DirectionDown, "New 12, 2025")
        addTitles("Newer", 12)
        waitUntil("they are there", TIMEOUT_MS) { boundsOf("New 12")?.left?.let { it >= left } == true }
        waitForIdle()
        assertEquals("New 12, 2025", focusedLabel())
        val card = checkNotNull(focusedBounds())
        assertTrue(card.left >= left && card.right <= WIDTH, "it is in sight: $card")
        assertTrue(boundsOf("Newer 12")?.isEmpty != false, "the newer ones are before it, out of sight")
    }

    private fun addTitles(name: String, count: Int) = runBlocking {
        for (number in 1..count) {
            store.powerSync.execute(
                """
                INSERT INTO titles (id, kind, tmdb_id, original_title, original_language, name, overview, tagline,
                    genres, year, runtime_minutes, poster, logo, status, fetched_at, added_at, updated_at)
                VALUES ('$name-${number.toString().padStart(2, '0')}', 'movie', ${1000 + number}, '$name $number', 'en',
                    '{"en":"$name $number"}', '{}', '{}', '[]', 2025, 90, '{}', '{}', 'Released', '$TS',
                    '${if (name == "New") 2030 else 2031}-01-01 00:00:${number.toString().padStart(2, '0')}+00', '$TS')
                """.trimIndent(),
            )
        }
    }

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

    private fun ComposeUiTest.pressUntil(key: Key, label: String) {
        val way = mutableListOf(focusedLabel())
        repeat(MAX_KEYS) {
            if (way.last() == label) return
            press(key)
            way += focusedLabel()
        }
        assertEquals(label, way.last(), "$way")
    }

    private fun ComposeUiTest.shows(text: String) = onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.boundsOf(text: String): Rect? =
        onAllNodes(hasText(text)).fetchSemanticsNodes().firstOrNull()?.boundsInWindow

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

    private fun ComposeUiTest.capture(name: String) {
        val image = Image.makeFromBitmap((this as SkikoComposeUiTest).captureToImage().asSkiaBitmap())
        File(screenshots, "$name.png").writeBytes(checkNotNull(image.encodeToData(EncodedImageFormat.PNG)).bytes)
    }

    private companion object {
        val WIDTH = TV_WIDTH_DP.toInt()
        const val MAX_KEYS = 24
        const val SEASONS = 20
        const val REACH = 9
        const val RING_MS = 3_000L
    }
}
