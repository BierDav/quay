package quay.ui.player

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import quay.api.generated.models.IntroInterval as IntroRequest

/**
 * The player's keyboard shortcuts on a [FakePlayer] while a HUD control that had focus goes away: the HUD hiding, or
 * a panel opening over it. And a TV's remote as the HUD hides or the player docks.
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

    @Test
    fun `a TV remote's key counts in the very moment the controls hide`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT, testTimeout = 6.minutes) {
            val remote = TvRemote()
            val fake = showPlayer(remote)
            mainClock.autoAdvance = false
            // In milliseconds after the last OK, a quarter of a frame apart around where the controls hide.
            val moments = 2_940L..2_972L step FRAME_MS / 4
            val phase = mainClock.currentTime % FRAME_MS
            val lost = moments.filter { after ->
                // Each round starts at the same point of a frame, so that a moment means the same in all of them.
                mainClock.advanceTimeBy((phase - mainClock.currentTime).mod(FRAME_MS), ignoreFrameDuration = true)
                // OK twice pauses and plays on, with the controls up.
                repeat(2) {
                    press(Key.Enter)
                    mainClock.advanceTimeBy(TICK_MS)
                }
                assertTrue(fake.session.playing, "the film plays")
                mainClock.advanceTimeBy(after - TICK_MS, ignoreFrameDuration = true)
                press(Key.DirectionDown)
                mainClock.advanceTimeBy(TICK_MS)
                val shown = onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().isNotEmpty()
                // Back hides the controls and gives the remote back to the video, for the next round.
                remote.back()
                mainClock.advanceTimeBy(TICK_MS)
                !shown
            }
            assertEquals(emptyList(), lost, "Down brings the controls back or keeps them, however late it comes")
        }

    @Test
    fun `moving up and down between the controls keeps them up`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT, testTimeout = 6.minutes) {
            showPlayer(TvRemote())
            var lastKey = mainClock.currentTime
            press(Key.DirectionUp)
            assertEquals("Pause", focusedLabel(), "Up focuses the play button")
            for ((key, from, to) in listOf(
                Triple(Key.DirectionDown, "Pause", "Seek"),
                Triple(Key.DirectionUp, "Seek", "12:00 / 2:00:00"),
            )) {
                // Shortly before the controls would hide, and on until after they would have.
                idle(lastKey + HUD_ALMOST_HIDDEN_MS - mainClock.currentTime)
                assertEquals(from, focusedLabel(), "the controls are still up as the key comes")
                val hidden = lastKey + HUD_TIMEOUT_MS
                lastKey = mainClock.currentTime
                press(key)
                assertEquals(to, focusedLabel(), "the remote moves between the controls")
                idle(hidden - mainClock.currentTime)
                assertEquals(to, focusedLabel(), "the controls stay up for a while after the last key")
            }
            idle(HUD_TIMEOUT_MS)
            assertEquals(0, onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().size, "then they hide")
        }

    @Test
    fun `docking the player while its controls show plays on`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT, testTimeout = 6.minutes) {
            var docked by mutableStateOf(false)
            val extras = object : PlayerExtras {
                override val videoOnly get() = docked
            }
            val fake = showPlayer(TvRemote(), extras)
            press(Key.DirectionUp)
            assertEquals(1, onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().size, "the controls show")
            idle(TICK_MS)
            // The subtitles come down to the docked video's edge on a spring, which swings past it.
            docked = true
            idle(2_000L)
            assertEquals(
                0,
                onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().size,
                "only the video shows",
            )
            assertTrue(fake.session.playing, "it plays on")
        }

    /** The player on a desktop-sized page, or with a TV's [remote], playing two hours of video from minute twelve. */
    private fun DesktopComposeUiTest.showPlayer(
        remote: TvRemote? = null,
        extras: PlayerExtras = PlayerExtras.None,
    ): FakePlayer {
        val fake = FakePlayer()
        val player = @Composable {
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
                extras = { extras },
                insets = WindowInsets(0),
            )
        }
        setContent { if (remote != null) TvRemoteScope(remote, onExit = {}) { player() } else player() }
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

    /** The description, or else the text, of what has focus; empty when nothing has or the video does. */
    private fun ComposeUiTest.focusedLabel(): String {
        val node = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull() ?: return ""
        val description = node.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
        return description ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
    }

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
        const val HUD_ALMOST_HIDDEN_MS = 2_600L
        const val TICK_MS = 300L

        /** How often the test's clock draws a frame. */
        const val FRAME_MS = 16L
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
