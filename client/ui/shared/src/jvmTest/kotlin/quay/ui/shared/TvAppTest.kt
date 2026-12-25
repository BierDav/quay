package quay.ui.shared

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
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
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.TITLE_WATCH_TAG
import quay.ui.shared.tv.TV_WIDTH_DP
import quay.ui.shared.tv.TvPlayerDock
import quay.ui.shared.tv.TvPlayerDockHost
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import quay.ui.theme.QuayTheme
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The whole app as a TV shows it, a pixel for each dp, with a library of its own and the remote's keys. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
abstract class TvAppTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    internal lateinit var store: ProfileSyncStore
    internal lateinit var platform: QuayPlatformBridge
    internal val remote = TvRemote()

    /** How often Back has left the app. */
    internal var exits = 0
    internal val screenshots =
        File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }

    @BeforeTest
    fun setUp() = runBlocking {
        // Navigation 3's entry lifecycle owners assert they run on Main;
        // an unconfined Main makes the test thread count as Main.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dbDir = Files.createTempDirectory("quay-tv").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId(PROFILE),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
        seed(store)
        platform = FakePlatform(mockApi())
    }

    @AfterTest
    fun tearDown() = runBlocking {
        SingletonImageLoader.reset()
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    /**
     * The app on a 16:9 TV [width] dp wide, once Home's watch button has focus. [uiState] is from the last run, whose
     * page can begin [at] another item. The app is laid out as on the TV; [density] gives it that many pixels for each
     * dp, and with [motion] pages move. With [dock] the app is under its player.
     */
    internal fun tvTest(
        width: Int,
        profiles: DeviceProfiles? = null,
        uiState: UiStateKeeper? = null,
        at: String = "Continue watching",
        density: Float = 1f,
        motion: Boolean = false,
        dock: TvPlayerDock? = null,
        body: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(
        (width * density).toInt(),
        (width * density).toInt() * 9 / 16,
        effectContext = TestMotion(if (motion) 1f else 0f),
        testTimeout = 6.minutes,
    ) {
        val library = OfflineFirstLibraryRepository(store.session.database)
        val session = QuaySession("Ada", "https://quay.test", store, library)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(density)) {
                QuayTheme {
                    Surface {
                        TvRemoteScope(remote, onExit = { exits++ }) {
                            UnderPlayer(dock) {
                                QuayApp(
                                    remember { HomeViewModel(library) },
                                    if (profiles == null) session else session.copy(profiles = profiles),
                                    platform,
                                    applyTheme = false,
                                    uiState = uiState,
                                    windowInsets = WindowInsets(32.dp, 21.dp, 32.dp, 21.dp),
                                    railTopPadding = RAIL_TOP,
                                )
                            }
                        }
                    }
                }
            }
        }
        waitUntil("$at has focus", TIMEOUT_MS) { focusedLabel().startsWith(at) }
        waitForIdle()
        body()
    }

    @Composable
    private fun UnderPlayer(dock: TvPlayerDock?, content: @Composable () -> Unit) {
        if (dock == null) {
            content()
        } else {
            TvPlayerDockHost(dock, player = { Box(Modifier.focusable()) }, content = content)
        }
    }

    /** From Home to the page of the title it shows first. */
    internal fun ComposeUiTest.openTitle() {
        press(Key.DirectionRight)
        assertEquals("More", focusedLabel())
        press(Key.Enter)
        waitUntil("the button has focus", TIMEOUT_MS) { atTitle() }
    }

    /** Whether a title's page is open, with the remote on its watch button. */
    internal fun ComposeUiTest.atTitle(): Boolean =
        onAllNodesWithTag(TITLE_WATCH_TAG).fetchSemanticsNodes().isNotEmpty() && focusedBounds() == watchBounds()

    internal fun ComposeUiTest.watchBounds(): Rect = onNodeWithTag(TITLE_WATCH_TAG).fetchSemanticsNode().boundsInRoot

    /** Presses a key of the remote; whichever window is on top gets it. */
    internal fun ComposeUiTest.press(key: Key) {
        onAllNodes(isRoot()).onFirst().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    internal fun ComposeUiTest.back() {
        runOnIdle { remote.back() }
        waitForIdle()
    }

    /** What has focus, in the window on top; that of a menu or a dialog comes after the pages'. */
    internal fun ComposeUiTest.focused(): SemanticsNode? = onAllNodes(isFocused()).fetchSemanticsNodes().lastOrNull()

    /** The text, or else the description, of what has focus; empty when nothing has. */
    internal fun ComposeUiTest.focusedLabel(): String {
        val config = focused()?.config ?: return ""
        val text = config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
        return text ?: config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty()
    }

    internal fun ComposeUiTest.focusedBounds(): Rect? = focused()?.boundsInWindow

    internal fun ComposeUiTest.pressUntil(key: Key, label: String) = pressUntil(key) { it == label }

    /** Presses [key] until what has focus is [there]. */
    internal fun ComposeUiTest.pressUntil(key: Key, there: (String) -> Boolean) {
        val way = mutableListOf(focusedLabel())
        repeat(MAX_KEYS) {
            if (there(way.last())) return
            press(key)
            way += focusedLabel()
        }
        assertTrue(there(way.last()), "$key doesn't lead there: $way")
    }

    internal fun ComposeUiTest.shows(text: String) = onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    internal fun ComposeUiTest.boundsOf(text: String): Rect? =
        onAllNodes(hasText(text)).fetchSemanticsNodes().firstOrNull()?.boundsInWindow

    internal fun ComposeUiTest.capture(name: String) {
        val image = Image.makeFromBitmap((this as SkikoComposeUiTest).captureToImage().asSkiaBitmap())
        File(screenshots, "$name.png").writeBytes(checkNotNull(image.encodeToData(EncodedImageFormat.PNG)).bytes)
    }

    /** [count] films without a video, the last one the newest; those with a later [year] come before them. */
    internal fun addTitles(name: String, count: Int, year: Int) = runBlocking {
        for (number in 1..count) {
            store.powerSync.execute(
                """
                INSERT INTO titles (id, kind, tmdb_id, original_title, original_language, name, overview, tagline,
                    genres, year, runtime_minutes, poster, logo, status, fetched_at, added_at, updated_at)
                VALUES ('$name-${number.toString().padStart(2, '0')}', 'movie', ${1000 + number}, '$name $number', 'en',
                    '{"en":"$name $number"}', '{}', '{}', '[]', 2025, 90, '{}', '{}', 'Released', '$TS',
                    '$year-01-01 00:00:${number.toString().padStart(2, '0')}+00', '$TS')
                """.trimIndent(),
            )
        }
    }

    internal companion object {
        const val TIMEOUT_MS = 15_000L
        const val MAX_KEYS = 40
        val WIDTH = TV_WIDTH_DP.toInt()

        /** How far down the TV app starts the rail. Its first item is then the nearest thing below a page's Back. */
        val RAIL_TOP = 19.5.dp
        val Rail = setOf("Home", "Search", "Downloads", "Account")
    }
}
