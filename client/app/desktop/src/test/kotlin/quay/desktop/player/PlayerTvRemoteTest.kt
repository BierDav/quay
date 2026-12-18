package quay.desktop.player

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.player.FullscreenTransition
import quay.ui.player.PlayerBackend
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerIconButton
import quay.ui.player.PlayerScreen
import quay.ui.player.PlayerStream
import quay.ui.player.PlayerWindow
import quay.ui.player.PointerActivity
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import quay.api.generated.models.IntroInterval as IntroRequest

/** The shared player as a TV's remote drives it (the browser app on a Samsung TV). */
@OptIn(ExperimentalTestApi::class)
class PlayerTvRemoteTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private val remote = TvRemote()

    @BeforeTest
    fun setUp() = runBlocking<Unit> {
        dbDir = Files.createTempDirectory("quay-player-tv").toFile()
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
    fun `on a TV the player offers no other screen, picture in picture or full screen`() =
        runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT) {
            showPlayer()
            press(Key.DirectionUp)
            assertTrue(labelled("Audio and subtitles").isNotEmpty(), "the HUD shows")
            assertTrue(labelled("Play on").isEmpty(), "no Connect button")
            assertTrue(labelled("Host action").isEmpty(), "none of the host's buttons")
            assertTrue(labelled("Full screen").isEmpty(), "no full screen button")
        }

    @Test
    fun `the remote reaches audio and subtitles, and playback settings, from the video`() =
        runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT) {
            showPlayer()
            for (button in listOf("Audio and subtitles", "Playback settings")) {
                press(Key.DirectionUp)
                assertTrue(focusTo(button), "the D-pad reaches $button")
                press(Key.Enter)
                assertTrue(onAllNodesWithText(button).fetchSemanticsNodes().isNotEmpty(), "$button opens")
                assertTrue(focusedLabel() != button, "focus moves into the panel")
                back()
                assertEquals(button, focusedLabel(), "closing the panel gives focus back to its button")
                back()
                assertTrue(focusedLabel() != button, "Back returns to the video")
            }
        }

    @Test
    fun `left and right from the video go to the seeker, not ten seconds on`() =
        runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT) {
            showPlayer()
            press(Key.DirectionRight)
            assertEquals("Seek", focusedLabel(), "the seeker has focus")
        }

    @Test
    fun `before the video knows its length the seeker offers no seek`() = runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT) {
        showPlayer()
        press(Key.DirectionRight)
        val seeker = labelled("Seek").single()
        assertNull(seeker.config.getOrNull(SemanticsActions.SetProgress), "a seek now would land on the start")
    }

    @Test
    fun `Back first hides the HUD that OK on the video brought up, and the next Back closes`() =
        runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT) {
            var closed = 0
            showPlayer(close = { closed++ })
            press(Key.Enter)
            assertTrue(labelled("Audio and subtitles").isNotEmpty(), "OK on the video brings the HUD up")
            back()
            assertEquals(0, closed, "the first Back only hides the HUD")
            assertTrue(labelled("Audio and subtitles").isEmpty(), "the HUD is hidden")
            back()
            assertEquals(1, closed, "the next Back closes the player")
        }

    @Test
    fun `Back as playback starts closes the player at once`() = runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT) {
        var closed = 0
        showPlayer(close = { closed++ })
        back()
        assertEquals(1, closed)
    }

    @Test
    fun `a focused glass button fills with the ink instead of wearing the ring`() =
        runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT) {
            showPlayer()
            press(Key.DirectionUp)
            assertTrue(focusTo("Audio and subtitles"))
            val bounds = labelled("Audio and subtitles").single().boundsInRoot
            val pixels = onRoot().captureToImage().toPixelMap()
            val (fill, ring) = with(density) { 16.dp.toPx() to 6.dp.toPx() }
            // Inside the 40 dp circle, clear of the icon: the fill. Just outside the 48 dp target: where a ring
            // would be.
            val inside = pixels[bounds.center.x.toInt(), (bounds.center.y - fill).toInt()]
            val beside = pixels[(bounds.left - ring).toInt(), bounds.center.y.toInt()]
            assertTrue(inside.luminance() > LIGHT, "the button fills, luminance ${inside.luminance()}")
            assertTrue(beside.luminance() < LIGHT, "no ring around it, luminance ${beside.luminance()}")
        }

    private fun ComposeUiTest.showPlayer(close: () -> Unit = {}) {
        setContent {
            TvRemoteScope(remote, onExit = {}) {
                PlayerScreen(
                    request = ARRIVAL,
                    store = store,
                    backend = StalledBackend,
                    hostScope = scope,
                    window = TvPageWindow,
                    close = close,
                    extras = { HostExtras },
                )
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.back() {
        runOnIdle { remote.back() }
        waitForIdle()
    }

    private fun ComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    /** Moves focus right along the HUD's top bar until [label] has it, or it can't go further. */
    private fun ComposeUiTest.focusTo(label: String): Boolean {
        repeat(MAX_MOVES) {
            if (focusedLabel() == label) return true
            press(Key.DirectionRight)
        }
        return focusedLabel() == label
    }

    private fun ComposeUiTest.labelled(label: String) = onAllNodesWithContentDescription(label).fetchSemanticsNodes()

    private fun ComposeUiTest.focusedLabel(): String =
        onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.label().orEmpty()

    private fun SemanticsNode.label(): String = config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
        ?: config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()

    /** A Quay Connect, a host button and a full screen to offer, which a TV leaves out. */
    private object HostExtras : PlayerExtras {
        override val hasConnect: Boolean get() = true

        @Composable
        override fun RowScope.Actions() {
            PlayerIconButton(Icons.Rounded.Star, "Host action", {})
        }

        @Composable
        override fun ColumnScope.ConnectPanel(close: () -> Unit) {
            Text("Devices")
        }
    }

    /** The stream never comes, so the session stays loading for as long as the test runs. */
    private object StalledBackend : PlayerBackend {
        override suspend fun open(videoId: String): PlayerStream = awaitCancellation()

        override suspend fun setIntro(videoId: String, interval: IntroRequest?) = Unit
    }

    /** A TV's page: the whole screen already, which could go full screen all the same. */
    private object TvPageWindow : PlayerWindow {
        override val isFullscreen = false
        override val fullscreenTransitions: Flow<FullscreenTransition> = emptyFlow()
        override val pointer: Flow<PointerActivity> = emptyFlow()

        override fun setFullscreen(fullscreen: Boolean) = Unit

        override fun hideCursorUntilMouseMoves() = Unit
    }

    private companion object {
        const val TV_WIDTH = 960
        const val TV_HEIGHT = 540
        const val MAX_MOVES = 8
        const val LIGHT = 0.8f
        val ARRIVAL = PlaybackRequest(
            titleId = "0195a000-0000-7000-8000-000000000001",
            videoId = "0195a000-0000-7000-8000-000000000002",
            title = "Arrival",
            episodeId = null,
            subtitle = null,
        )
    }
}
