package quay.ui.player

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.PlaybackRequest
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.minutes
import quay.api.generated.models.IntroInterval as IntroRequest

/**
 * The player's keyboard shortcuts on a [FakePlayer] while a HUD control that had focus goes away: the HUD hiding, or
 * a panel opening over it.
 */
@OptIn(ExperimentalTestApi::class)
class PlayerKeyboardTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore

    @BeforeTest
    fun setUp() = runBlocking<Unit> {
        dbDir = Files.createTempDirectory("quay-player-keyboard").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId("p-1"),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
    }

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
    }

    @Test
    fun `the keyboard keeps working after a panel opened with a click closes`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT, testTimeout = 6.minutes) {
            val fake = showPlayer()
            idle(HUD_TIMEOUT_MS)
            tapVideo()
            // The click focuses the button, which goes away with the HUD as the panel opens.
            onNodeWithContentDescription("Audio and subtitles").performMouseInput { click(center) }
            idle(TICK_MS)
            assertEquals(1, panels(), "the panel opens")
            press(Key.Escape)
            idle(TICK_MS)
            assertEquals(0, panels(), "Escape closes it")
            press(Key.Spacebar)
            assertFalse(fake.session.playing, "Space pauses after Escape closed the panel")

            tapVideo()
            onNodeWithContentDescription("Playback settings").performMouseInput { click(center) }
            idle(TICK_MS)
            onNodeWithContentDescription("Dismiss player panel").performMouseInput { click(Offset(1f, 1f)) }
            idle(TICK_MS)
            val playing = fake.session.playing
            press(Key.Spacebar)
            assertNotEquals(playing, fake.session.playing, "Space works after a click outside closed the panel")
        }

    @Test
    fun `the keyboard keeps working after the HUD hides with a control focused`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT, testTimeout = 6.minutes) {
            val fake = showPlayer()
            tapVideo()
            press(Key.Tab)
            assertEquals("Back", focusedLabel(), "Tab focuses the HUD's first control")
            idle(HUD_TIMEOUT_MS)
            assertEquals(0, onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().size, "the HUD hides")
            press(Key.Spacebar)
            assertFalse(fake.session.playing, "Space pauses")
        }

    /** The player on a desktop-sized page, two hours of video playing from twelve minutes in. */
    private fun DesktopComposeUiTest.showPlayer(): FakePlayer {
        val fake = FakePlayer()
        setContent {
            fake.dispatcher = rememberCoroutineScope().coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
            PlayerScreen(
                request = REQUEST,
                processing = null,
                store = store,
                backend = FakeBackend,
                hostScope = scope,
                window = PageWindow,
                close = {},
                newPlayer = fake::newPlayer,
                insets = WindowInsets(0),
            )
        }
        waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.engine.sessions.isNotEmpty() }
        waitForIdle()
        fake.session.ready(DURATION_MS)
        fake.session.advance(START_MS)
        idle(TICK_MS)
        return fake
    }

    private fun DesktopComposeUiTest.idle(ms: Long) {
        mainClock.advanceTimeBy(ms)
        waitForIdle()
    }

    private fun ComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    private fun DesktopComposeUiTest.tapVideo() {
        onRoot().performTouchInput { click(center) }
        idle(TICK_MS)
    }

    private fun ComposeUiTest.panels(): Int =
        onAllNodesWithContentDescription("Dismiss player panel").fetchSemanticsNodes().size

    private fun ComposeUiTest.focusedLabel(): String = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull().orEmpty()

    private object FakeBackend : PlayerBackend {
        override suspend fun open(videoId: String) = PlayerStream("fake://$videoId.m3u8")

        override suspend fun setIntro(videoId: String, interval: IntroRequest?) = Unit
    }

    private object PageWindow : PlayerWindow {
        override val isFullscreen = false
        override val canFullscreen = false
        override val fullscreenTransitions: Flow<FullscreenTransition> = emptyFlow()
        override val pointer: Flow<PointerActivity> = emptyFlow()

        override fun setFullscreen(fullscreen: Boolean) = Unit

        override fun hideCursorUntilMouseMoves() = Unit
    }

    private companion object {
        const val WIDTH = 915
        const val HEIGHT = 412
        const val DURATION_MS = 2 * 60 * 60 * 1_000L
        const val START_MS = 12 * 60 * 1_000L
        const val HUD_TIMEOUT_MS = 3_500L
        const val TICK_MS = 300L
        const val OPEN_TIMEOUT_MS = 10_000L
        val REQUEST = PlaybackRequest(
            titleId = "0195a000-0000-7000-8000-000000000001",
            videoId = "0195a000-0000-7000-8000-000000000002",
            title = "Arrival",
            episodeId = null,
            subtitle = null,
        )
    }
}
