package quay.ui.shared

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import coil3.SingletonImageLoader
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.data.model.ProfileId
import quay.data.repository.OfflineFirstLibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.tv.TvPlayerDock
import quay.ui.shared.tv.TvPlayerDockHost
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import quay.ui.theme.QuayTheme
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Where a TV remote's focus goes between the rail, the pages and the player over them, in the whole app: Home's
 * artwork runs under the rail, and its hero keeps titles that aren't on show composed in the same place.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class TvFocusTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private lateinit var platform: FakePlatform
    private val remote = TvRemote()
    private val dock = TvPlayerDock()
    private val motion = TestMotion()
    private val screenshots = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }

    @BeforeTest
    fun setUp() = runBlocking {
        // Navigation 3's entry lifecycle owners assert they run on Main;
        // an unconfined Main makes the test thread count as Main.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dbDir = Files.createTempDirectory("quay-tv-focus").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId(PROFILE),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
        seed(store)
        useFakeArtwork()
        platform = FakePlatform(mockApi(heroBackdrops = true))
    }

    @AfterTest
    fun tearDown() = runBlocking {
        SingletonImageLoader.reset()
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    @Test
    fun `Right leads from the rail back into Home, to the item Left came from`() {
        for (insets in Insets) {
            tvTest(insets) {
                assertEquals(WATCH, leftToRail())
                assertEquals("Account", focusedLabel(), "Left reaches the rail")
                go(Key.DirectionRight)
                assertEquals(WATCH, focusedLabel(), "Right goes back into Home")

                // From a card further down Home, too, and from another item of the rail than the one Left reached.
                press(Key.DirectionDown) { it == "Test Movie, 2023" }
                val card = leftToRail()
                go(Key.DirectionUp)
                assertEquals("Downloads", focusedLabel())
                go(Key.DirectionRight)
                assertEquals(card, focusedLabel(), "Right goes back to the card")
            }
        }
    }

    @Test
    fun `the Home shelf moves under the focus ring even when all its cards fit`() = tvTest(TvInsets) {
        press(Key.DirectionDown) { it == "Top 10 series today" }
        go(Key.DirectionDown)
        fun left() = onAllNodes(isFocused()).fetchSemanticsNodes().single().positionInRoot.x
        capture("tv-shelf-first")
        val margin = left()
        assertTrue("Catalog Show" in focusedLabel(), focusedLabel())
        go(Key.DirectionRight)
        assertTrue("Harbour Line" in focusedLabel(), focusedLabel())
        assertEquals(margin, left())
        capture("tv-shelf-second")
        go(Key.DirectionRight)
        assertTrue("Test Show recommendation" in focusedLabel(), focusedLabel())
        assertEquals(margin, left())
        go(Key.DirectionLeft)
        assertTrue("Harbour Line" in focusedLabel(), focusedLabel())
        assertEquals(margin, left())
    }

    @Test
    fun `Right leads from the rail into the other pages, also while the player plays docked`() = tvTest(TvInsets) {
        for (docked in listOf(false, true)) {
            if (docked) {
                runOnIdle { dock.show("Test Show") }
                waitForFocus(PLAYER)
                runOnIdle { dock.dock() }
                waitForIdle()
            }
            open("Search")
            waitForFocus(SEARCH_FIELD)
            // In the search field Left moves its cursor, so Down leaves it first.
            press(Key.DirectionDown) { it != SEARCH_FIELD }
            assertRoundTrip("Search, docked=$docked")

            open("Account")
            assertRoundTrip("Account, docked=$docked")

            open("Home")
            waitForFocus(WATCH)
            press(Key.DirectionRight) { it == "More" }
            go(Key.Enter)
            waitForFocus(WATCH)
            assertRoundTrip("a title's page, docked=$docked")
            runOnIdle { remote.back() }
            waitForFocus("More")

            press(Key.DirectionDown) { it == "Top 10 series today" }
            go(Key.Enter)
            waitForFocus("Back")
            press(Key.DirectionDown) { it == "Catalog Show, 2024" }
            assertRoundTrip("a row of the feed, docked=$docked")
            assertEquals(docked, dock.docked, "the remote only moved through the pages")
        }
    }

    @Test
    fun `Left from the hero's button leads to the rail, not to a title that isn't on show`() {
        for (insets in Insets) {
            tvTest(insets) {
                go(Key.DirectionLeft)
                assertEquals("Account", focusedLabel(), "the title before offers Explore, unseen")

                // Below More is the arrow to the title before, or the film's dot. Either turns the hero to the film,
                // which has the show with its watch button and More before it.
                press(Key.DirectionRight) { it == "More" }
                go(Key.DirectionDown)
                go(Key.Enter)
                press(Key.DirectionLeft) { it in RAIL }
                press(Key.DirectionRight) { it == "Explore" }
                go(Key.DirectionLeft)
                assertEquals("Account", focusedLabel(), "the title before offers to continue watching, unseen")
                go(Key.DirectionRight)
                assertEquals("Explore", focusedLabel())
            }
        }
    }

    @Test
    fun `Right from the rail while the hero turns leads to the title that comes in`() = tvTest(TvInsets) {
        // The hero turns from the show after 28 seconds, and from the film after 9. The buttons of the title that
        // leaves move by 113 dp: Right comes once in the first half of the turn and once in the second.
        val late = listOf(Turn(28_000, moved = 15f, to = "Explore"), Turn(9_000, moved = 90f, to = WATCH)).filter {
            val button = onAllNodes(isFocused()).fetchSemanticsNodes().single()
            val rest = button.positionInRoot.x
            val leaving = SemanticsMatcher("the button of the title that leaves") { node -> node.id == button.id }
            fun left() = onAllNodes(leaving).fetchSemanticsNodes().firstOrNull()?.positionInRoot?.x
            leftToRail()
            mainClock.autoAdvance = false
            mainClock.advanceTimeBy(it.after - 500)
            motion.scale = 1f
            advanceUntil { rest - (left() ?: rest) >= it.moved }
            assertTrue(rest - (left() ?: rest) >= it.moved, "the hero is turning when Right comes")
            capture("tv-focus-turn-${it.moved}")
            onRoot().performKeyInput { pressKey(Key.DirectionRight) }
            advanceUntil { focusedLabel() == it.to }
            capture("tv-focus-turn-${it.moved}-right")
            assertEquals(it.to, focusedLabel(), "Right leads to the title that comes in")
            val whileTurning = left() != null
            motion.scale = 0f
            mainClock.autoAdvance = true
            waitForFocus(it.to)
            !whileTurning
        }
        assertEquals(emptyList(), late, "focus is on the title that comes in before the turn has ended")
    }

    @Test
    fun `focus goes back to the button that opened the player once it closes or docks`() = tvTest(TvInsets) {
        go(Key.Enter)
        waitForFocus(PLAYER)
        runOnIdle { dock.ended() }
        waitForIdle()
        assertEquals(WATCH, focusedLabel(), "closed over Home")

        press(Key.DirectionRight) { it == "More" }
        go(Key.Enter)
        waitForFocus(WATCH)
        go(Key.Enter)
        waitForFocus(PLAYER)
        runOnIdle { dock.dock() }
        waitForIdle()
        assertEquals(WATCH, focusedLabel(), "docked over a title's page")
    }

    @Test
    fun `focus goes back to the rail if the player was brought back from there`() = tvTest(TvInsets) {
        // Not the rail's first item, where focus would land without knowing where it was.
        open("Search")
        waitForFocus(SEARCH_FIELD)
        press(Key.DirectionDown) { it != SEARCH_FIELD }
        leftToRail()
        repeat(RAIL.size) { if (focusedLabel() != "Home") go(Key.DirectionUp) }
        go(Key.DirectionDown)
        for (leave in listOf<() -> Unit>({ dock.dock() }, { dock.ended() })) {
            assertEquals("Search", focusedLabel())
            runOnIdle { dock.show("Test Show") }
            waitForFocus(PLAYER)
            runOnIdle(leave)
            waitForIdle()
        }
        assertEquals("Search", focusedLabel(), "after it closed")
    }

    /** A turn of the hero, [after] so many milliseconds without focus, with Right once the leaving buttons [moved]. */
    private data class Turn(val after: Long, val moved: Float, val to: String)

    /** Left until the rail has focus, and the item Left came from. */
    private fun ComposeUiTest.leftToRail(): String {
        var from = focusedLabel()
        press(Key.DirectionLeft) { label ->
            if (label !in RAIL) from = label
            label in RAIL
        }
        return from
    }

    /** Left until the rail has focus, then Right, which leads back into the [page]. */
    private fun ComposeUiTest.assertRoundTrip(page: String) {
        waitUntil("$page has focus", TIMEOUT_MS) { focusedLabel() !in RAIL + "" }
        leftToRail()
        go(Key.DirectionRight)
        assertTrue(focusedLabel() !in RAIL + "", "$page: Right goes back into it, not to ${focusedLabel()}")
    }

    /** Opens [tab] from the rail. */
    private fun ComposeUiTest.open(tab: String) {
        leftToRail()
        repeat(RAIL.size) { if (focusedLabel() != tab) go(Key.DirectionUp) }
        repeat(RAIL.size) { if (focusedLabel() != tab) go(Key.DirectionDown) }
        assertEquals(tab, focusedLabel())
        go(Key.Enter)
    }

    /**
     * Presses [key] until what has focus is [wanted]. The library is read off the main thread, which waiting for idle
     * doesn't wait for, so an item may only come with a later press.
     */
    private fun ComposeUiTest.press(key: Key, wanted: (label: String) -> Boolean) =
        waitUntil("a wanted item has focus after $key", TIMEOUT_MS) {
            wanted(focusedLabel()).also { if (!it) go(key) }
        }

    private fun ComposeUiTest.waitForFocus(label: String) {
        runCatching { waitUntil(timeoutMillis = TIMEOUT_MS) { focusedLabel() == label } }
        assertEquals(label, focusedLabel())
    }

    private fun ComposeUiTest.advanceUntil(done: () -> Boolean) =
        repeat(MAX_FRAMES) { if (!done()) mainClock.advanceTimeByFrame() }

    private fun ComposeUiTest.go(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    /** The text, or else the description, of what has focus; empty when nothing has. */
    private fun ComposeUiTest.focusedLabel(): String {
        val node = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull() ?: return ""
        val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
        return text ?: node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty()
    }

    /** The app on a TV, as the browser app shows it there, once Home's watch button has focus. */
    private fun tvTest(insets: WindowInsets, body: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(960, 540, effectContext = motion, testTimeout = 6.minutes) {
            val bridge = PlayingPlatform(platform, dock)
            val library = OfflineFirstLibraryRepository(store.session.database)
            setContent {
                QuayTheme {
                    Surface {
                        TvRemoteScope(remote, onExit = {}) {
                            TvPlayerDockHost(dock, player = { StandInPlayer() }) {
                                val viewModel = remember { HomeViewModel(library) }
                                val session = QuaySession("Ada", "https://quay.test", store, library)
                                QuayApp(viewModel, session, bridge, applyTheme = false, windowInsets = insets)
                            }
                        }
                    }
                }
            }
            waitForFocus(WATCH)
            waitForIdle()
            body()
        }

    /** Takes the remote's focus while it is full screen, as the real player does. */
    @Composable
    private fun StandInPlayer() {
        val focus = remember { FocusRequester() }
        LaunchedEffect(dock.full) { if (dock.full) focus.requestFocus() }
        Box(
            Modifier.fillMaxSize().background(Color(0xFF1565C0)).semantics { contentDescription = PLAYER }
                .focusRequester(focus).focusable(),
        )
    }

    /** Plays over the pages, as the browser app does. */
    private class PlayingPlatform(inner: QuayPlatformBridge, private val dock: TvPlayerDock) :
        QuayPlatformBridge by inner {
        override fun play(request: PlaybackRequest) = dock.show(request.title)
    }

    private fun ComposeUiTest.capture(name: String) {
        val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(screenshots, "$name.png").writeBytes(requireNotNull(png).bytes)
    }

    private companion object {
        const val WATCH = "Continue watching, S1 · E2"
        const val PLAYER = "Player"
        const val SEARCH_FIELD = "Search movies and shows"
        const val TIMEOUT_MS = 15_000L
        const val MAX_FRAMES = 100
        val RAIL = setOf("Home", "Search", "Downloads", "Account")

        /** A TV's: beside them Home is narrow, with its copy centred and only dots to turn the hero. */
        val TvInsets = WindowInsets(left = 24.dp, top = 16.dp, right = 24.dp, bottom = 16.dp)

        /** Without any, Home is wide, with arrows beside the dots. */
        val Insets = listOf(TvInsets, WindowInsets(0))
    }
}
