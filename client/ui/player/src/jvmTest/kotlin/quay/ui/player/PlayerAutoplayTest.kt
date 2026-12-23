package quay.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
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
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.NextEpisodeTiming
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
import kotlin.time.Duration.Companion.minutes

/**
 * Whether the next episode starts by itself in the credits, as the profile's autoplay setting says, and the toggle for
 * it in the player's settings: the shared player screen on a [FakePlayer], ten seconds before the first of two episodes
 * ends. The states land as PNGs beside [PlayerOverlayTest]'s.
 */
@OptIn(ExperimentalTestApi::class)
class PlayerAutoplayTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private var advanced: PlaybackRequest? = null
    private val autoplayToggle = isToggleable() and hasText("Autoplay")
    private val screenshots =
        File(System.getProperty("quay.screenshotDir") ?: "build/screenshots", "player").apply { mkdirs() }

    @BeforeTest
    fun setUp() = runBlocking<Unit> {
        dbDir = Files.createTempDirectory("quay-player-autoplay").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId("p-1"),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
        val db = store.powerSync
        db.execute("INSERT INTO seasons (id, title_id, number) VALUES ('season', 'show', 1)")
        db.execute(
            "INSERT INTO episodes (id, season_id, title_id, number, name) VALUES " +
                "('first', 'season', 'show', 1, '{}'), ('second', 'season', 'show', 2, '{}')",
        )
        db.execute(
            "INSERT INTO videos (id, title_id, episode_id, state) VALUES " +
                "('first-video', 'show', 'first', 'ready'), ('second-video', 'show', 'second', 'ready')",
        )
    }

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
    }

    @Test
    fun `the next episode starts by itself five seconds into the credits`() = player(tv = false) {
        playIntoCredits(tv = false)
        idle(COUNTDOWN_MS - 1_000)
        assertEquals(null, advanced, "the countdown still runs")
        idle(2_000)
        assertEquals("second-video", advanced?.videoId)
    }

    @Test
    fun `with autoplay off the next episode is offered through the end, but only starts when asked`() {
        // The profile's row as sync brings it.
        runBlocking {
            store.powerSync.execute(
                "INSERT INTO profiles (id, username, autoplay_next, updated_at) " +
                    "VALUES ('p-1', 'ada', 0, '2026-12-23 01:00:00+00')",
            )
        }
        player(tv = false) {
            val fake = playIntoCredits(tv = false)
            idle(COUNTDOWN_MS * 2)
            assertEquals(null, advanced, "it does not start by itself in the credits")
            // The last session is the next episode's, loaded ahead.
            fake.engine.sessions.first().end()
            idle(COUNTDOWN_MS * 2)
            assertEquals(null, advanced, "nor once the episode ended")
            capture("phone-next-episode-autoplay-off")
            onNodeWithTag(NEXT_EPISODE_TAG).performClick()
            idle(TICK_MS)
            assertEquals("second-video", advanced?.videoId)
        }
    }

    @Test
    fun `turning autoplay off in a phone's playback settings stops the running countdown`() = player(tv = false) {
        playIntoCredits(tv = false)
        idle(1_000)
        onRoot().performTouchInput { click(center) }
        idle(TICK_MS)
        openSettings()
        onNodeWithText("Speed").performTouchInput { swipe(center, center - Offset(0f, 250f)) }
        idle(TICK_MS)
        onNode(autoplayToggle).assertIsOn().performClick()
        assertAutoplayStopped("phone-autoplay-off")
    }

    @Test
    fun `turning autoplay off in a TV's playback settings stops the running countdown`() = player(tv = true) {
        playIntoCredits(tv = true)
        idle(1_000)
        press(Key.DirectionUp)
        openSettings()
        // Past the rows of video sizes and speeds.
        var presses = 0
        while (onAllNodes(autoplayToggle and isFocused()).fetchSemanticsNodes().isEmpty() && presses++ < MAX_PRESSES) {
            press(Key.DirectionDown)
        }
        onNode(autoplayToggle).assertIsOn().assertIsFocused()
        press(Key.Enter)
        assertAutoplayStopped("tv-autoplay-off")
    }

    private fun DesktopComposeUiTest.assertAutoplayStopped(screenshot: String) {
        idle(TICK_MS)
        onNode(autoplayToggle).assertIsOff()
        capture(screenshot)
        idle(COUNTDOWN_MS * 2)
        assertEquals(null, advanced)
        onNodeWithTag(NEXT_EPISODE_TAG).assertDoesNotExist()
        // A tap beside the card closes it.
        onRoot().performTouchInput { click(centerLeft + Offset(40f, 0f)) }
        idle(1_000)
        onNodeWithTag(NEXT_EPISODE_TAG).assertExists("the next episode is still offered")
    }

    private fun player(tv: Boolean, test: suspend DesktopComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(if (tv) 960 else 915, if (tv) 540 else 412, testTimeout = 6.minutes, block = test)

    /**
     * Plays the first episode from the start of its credits until the next one is offered. From then on only [idle]
     * moves the clock: waiting for the player to come to rest would run the countdown to its end.
     */
    private fun DesktopComposeUiTest.playIntoCredits(tv: Boolean): FakePlayer {
        val fake = FakePlayer()
        val remote = TvRemote()
        setContent {
            val player = @Composable {
                fake.dispatcher =
                    rememberCoroutineScope().coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
                PlayerScreen(
                    request = FIRST,
                    store = store,
                    backend = FakeBackend,
                    hostScope = scope,
                    window = PageWindow,
                    close = {},
                    newPlayer = fake::newPlayer,
                    playNext = { advanced = it },
                )
            }
            if (tv) TvRemoteScope(remote, onExit = {}) { player() } else player()
        }
        waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.engine.sessions.isNotEmpty() }
        waitForIdle()
        mainClock.autoAdvance = false
        fake.session.ready(DURATION_MS)
        waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) {
            mainClock.advanceTimeByFrame()
            onAllNodesWithTag(NEXT_EPISODE_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        return fake
    }

    private fun DesktopComposeUiTest.openSettings() {
        onNodeWithContentDescription("Playback settings").performClick()
        idle(TICK_MS)
    }

    private fun DesktopComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        idle(TICK_MS)
    }

    private fun DesktopComposeUiTest.idle(ms: Long) {
        mainClock.advanceTimeBy(ms)
        waitForIdle()
    }

    private fun DesktopComposeUiTest.capture(name: String) {
        val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(screenshots, "$name.png").writeBytes(checkNotNull(png).bytes)
    }

    private object FakeBackend : PlayerBackend {
        override suspend fun open(videoId: String) = PlayerStream("fake://$videoId.m3u8")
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
        const val DURATION_MS = 45 * 60 * 1_000L
        const val COUNTDOWN_MS = NextEpisodeTiming.COUNTDOWN_MS
        const val TICK_MS = 300L
        const val MAX_PRESSES = 6
        const val OPEN_TIMEOUT_MS = 10_000L
        val FIRST = PlaybackRequest(
            titleId = "show",
            episodeId = "first",
            videoId = "first-video",
            title = "Show",
            subtitle = null,
            startPositionSeconds = (DURATION_MS - NextEpisodeTiming.FALLBACK_CREDITS_MS) / 1_000.0,
        )
    }
}
