package quay.ui.shared

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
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
    fun `Right leads from the rail back into Home, to the item Left came from`() = tvTest {
        go(Key.DirectionLeft, Key.DirectionLeft)
        assertEquals("Account", focusedLabel(), "Left reaches the rail")
        capture("tv-focus-rail")
        go(Key.DirectionRight)
        assertEquals(WATCH, focusedLabel(), "Right goes back into Home")
        capture("tv-focus-rail-right")

        // From a card further down Home, too, and from another item of the rail than the one Left reached.
        until("Test Movie, 2023", Key.DirectionDown)
        go(Key.DirectionLeft, Key.DirectionUp)
        assertEquals("Downloads", focusedLabel())
        go(Key.DirectionRight)
        assertEquals("Test Movie, 2023", focusedLabel())
    }

    @Test
    fun `Right leads from the rail into the other pages, also while the player plays docked`() = tvTest {
        for (docked in listOf(false, true)) {
            if (docked) runOnIdle { dock.show("Test Show") }
            if (docked) runOnIdle { dock.dock() }
            waitForIdle()
            // From the search field Left moves its cursor, so Down leaves it first.
            open("Search")
            assertEquals("Search movies and shows", focusedLabel())
            go(Key.DirectionDown)
            assertRoundTrip("Search, docked=$docked")

            open("Account")
            assertRoundTrip("Account, docked=$docked")

            open("Home")
            until("More", Key.DirectionRight)
            go(Key.Enter)
            assertTrue(focusedLabel() != "More", "a title's page has focus")
            assertRoundTrip("a title's page, docked=$docked")
            runOnIdle { remote.back() }
            waitForIdle()

            until("Top 10 series today", Key.DirectionDown)
            go(Key.Enter, Key.DirectionDown)
            assertEquals("Catalog Show, 2024", focusedLabel())
            assertRoundTrip("a row of the feed, docked=$docked")
            assertEquals(docked, dock.docked, "the remote only moved through the pages")
        }
    }

    @Test
    fun `Left from the hero's button leads to the rail, not to a title that isn't on show`() = tvTest {
        go(Key.DirectionLeft)
        assertEquals("Account", focusedLabel(), "the title before offers Explore, unseen")
        capture("tv-focus-hero-left")

        // Turned back by one, the hero has a title before it with a watch button and More.
        go(Key.DirectionRight)
        until("Previous featured title", Key.DirectionDown)
        go(Key.Enter)
        until("Explore", Key.DirectionLeft, Key.DirectionRight)
        go(Key.DirectionLeft)
        assertEquals("Account", focusedLabel(), "the title before offers to continue watching, unseen")
        go(Key.DirectionRight)
        assertEquals("Explore", focusedLabel())
    }

    @Test
    fun `focus goes back to the button that opened the player once it closes or docks`() = tvTest {
        go(Key.Enter)
        assertEquals(PLAYER, focusedLabel())
        runOnIdle { dock.ended() }
        waitForIdle()
        assertEquals(WATCH, focusedLabel(), "closed over Home")

        go(Key.DirectionRight, Key.Enter)
        until(WATCH, Key.DirectionDown)
        go(Key.Enter)
        assertEquals(PLAYER, focusedLabel())
        runOnIdle { dock.dock() }
        waitForIdle()
        assertEquals(WATCH, focusedLabel(), "docked over a title's page")
        capture("tv-focus-player-docked")

        // Brought back while the rail had focus, the player gives it back to the rail.
        go(Key.DirectionLeft, Key.DirectionUp)
        assertEquals("Downloads", focusedLabel())
        runOnIdle { dock.expand() }
        waitForIdle()
        assertEquals(PLAYER, focusedLabel())
        runOnIdle { dock.dock() }
        waitForIdle()
        assertEquals("Downloads", focusedLabel(), "docked again")
    }

    /** Left until the rail has focus, then Right, which leads back into the [page]. */
    private fun ComposeUiTest.assertRoundTrip(page: String) {
        repeat(MAX_PRESSES) { if (focusedLabel() !in RAIL) go(Key.DirectionLeft) }
        assertTrue(focusedLabel() in RAIL, "$page: Left reaches the rail, not ${focusedLabel()}")
        go(Key.DirectionRight)
        assertTrue(focusedLabel() !in RAIL + "", "$page: Right goes back into it, not to ${focusedLabel()}")
    }

    /** Opens [tab] from the rail. */
    private fun ComposeUiTest.open(tab: String) {
        repeat(MAX_PRESSES) { if (focusedLabel() !in RAIL) go(Key.DirectionLeft) }
        until(tab, Key.DirectionUp, Key.DirectionDown)
        go(Key.Enter)
    }

    /** Presses [key] until [label] has focus, or [orElse] if that doesn't lead there. */
    private fun ComposeUiTest.until(label: String, key: Key, orElse: Key = key) {
        for (next in listOf(key, orElse)) repeat(MAX_PRESSES) { if (focusedLabel() != label) go(next) }
        assertEquals(label, focusedLabel())
    }

    private fun ComposeUiTest.go(key: Key, then: Key? = null) {
        for (next in listOfNotNull(key, then)) {
            onRoot().performKeyInput { pressKey(next) }
            waitForIdle()
        }
    }

    /** The text, or else the description, of what has focus; empty when nothing has. */
    private fun ComposeUiTest.focusedLabel(): String {
        val node = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull() ?: return ""
        val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
        return text ?: node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty()
    }

    /** The app on a TV, as the browser app shows it there, once Home's watch button has focus. */
    private fun tvTest(body: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(960, 540, effectContext = TestMotion(), testTimeout = 6.minutes) {
            val bridge = PlayingPlatform(platform, dock)
            val library = OfflineFirstLibraryRepository(store.session.database)
            setContent {
                QuayTheme {
                    Surface {
                        TvRemoteScope(remote, onExit = {}) {
                            TvPlayerDockHost(dock, player = { StandInPlayer() }) {
                                val viewModel = remember { HomeViewModel(library) }
                                val session = QuaySession("Ada", "https://quay.test", store, library)
                                QuayApp(viewModel, session, bridge, applyTheme = false)
                            }
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 15_000) { focusedLabel() == WATCH }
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
        const val MAX_PRESSES = 12
        val RAIL = setOf("Home", "Search", "Downloads", "Account")
    }
}
