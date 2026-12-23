package quay.ui.player

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.api.connect.ConnectVideoProcessing
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.UiStateStorage
import quay.ui.shared.tv.TV_SEEK_SETTLE_MS
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.ContinuationInterceptor
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * The shared player screen on a [FakePlayer]: every state of its overlay (opening, playing, paused, buffering, failed,
 * controls shown and hidden, seeking) at a phone's and a TV's size, without video, a device or an emulator. Each
 * state is saved as a PNG under `build/screenshots/player/` (or `-Dquay.screenshotDir`) to look at.
 */
@OptIn(ExperimentalTestApi::class)
class PlayerOverlayTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private val remote = TvRemote()
    private val screenshots =
        File(System.getProperty("quay.screenshotDir") ?: "build/screenshots", "player").apply { mkdirs() }

    @BeforeTest
    fun setUp() = runBlocking<Unit> {
        dbDir = Files.createTempDirectory("quay-player-overlay").toFile()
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
    fun `a live episode starts at zero when its seekable range arrives after readiness`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            val fake = showPlayer(tv = false, backend = LiveBackend)
            fake.session.advance(836_760L)
            fake.session.ready(0L)
            idle(TICK_MS)
            assertTrue(spinnerShows())
            assertEquals(0f, fake.session.appliedVolume)
            fake.session.seekableMs = 0L..850_000L
            idle(2_000L)
            assertEquals(listOf(0L), fake.session.seeks)
            assertTrue(fake.session.playing)
            assertEquals(1f, fake.session.appliedVolume)
            assertFalse(spinnerShows())
        }

    @Test
    fun `pause and volume changes survive a late live range`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            lateinit var session: PlayerSession
            val fake =
                showPlayer(tv = false, backend = LiveBackend, request = ARRIVAL.copy(startPositionSeconds = 42.0)) {
                    session = it
                    PlayerExtras.None
                }
            fake.session.ready(0L)
            idle(TICK_MS)
            runOnIdle {
                session.pause()
                session.volume = 0.4f
            }
            idle(TICK_MS)
            assertEquals(0f, fake.session.appliedVolume)
            fake.session.seekableMs = 0L..850_000L
            idle(2_000L)
            assertEquals(listOf(42_000L), fake.session.seeks)
            assertFalse(fake.session.playing)
            assertEquals(0.4f, fake.session.appliedVolume)
            assertFalse(spinnerShows())
        }

    @Test
    fun `a missing live range stops muted playback and retries`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            lateinit var session: PlayerSession
            val fake = showPlayer(tv = false, backend = LiveBackend) {
                session = it
                PlayerExtras.None
            }
            val first = fake.session
            first.ready(0L)
            idle(TICK_MS)
            assertTrue(first.playing)
            assertEquals(0f, first.appliedVolume)
            waitUntil("the missing range schedules a retry", timeoutMillis = 30_000) {
                session.retryAtMs != null || fake.session !== first
            }
            waitForIdle()
            assertFalse(first.playing)
            assertEquals(1f, first.appliedVolume)
            assertTrue(first.seeks.isEmpty())
            idle(1_500L)
            waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.session !== first }
            fake.session.seekableMs = 0L..850_000L
            fake.session.ready(0L)
            idle(TICK_MS)
            assertEquals(0L, fake.session.startedAtMs)
            assertFalse(spinnerShows())
        }

    @Test
    fun `the HUD tracks only the playing video and clears on completion`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            val row = ConnectVideoProcessing(
                id = ARRIVAL.videoId,
                titleId = ARRIVAL.titleId,
                state = "packaging",
                stage = "encoding",
                progress = 0.37,
                createdAt = Instant.fromEpochMilliseconds(0),
            )
            val replacement = row.copy(id = "replacement", progress = 0.75)
            val processing = MutableStateFlow(listOf(replacement, row))
            startPlaying(showPlayer(tv = false, processing = processing))
            idle(HUD_TIMEOUT_MS)
            assertTrue(texts("Processing · Encoding 37%").isEmpty())
            tapVideo()
            val badge = onNodeWithText("Processing · Encoding 37%").fetchSemanticsNode().boundsInRoot
            val settings = onNodeWithContentDescription("Playback settings").fetchSemanticsNode().boundsInRoot
            assertTrue(badge.top >= settings.bottom && badge.right > PHONE_WIDTH * 0.9f)
            processing.value = listOf(replacement, row.copy(progress = 0.5))
            idle(TICK_MS)
            assertTrue(texts("Processing · Encoding 50%").isNotEmpty())
            processing.value = listOf(replacement)
            idle(TICK_MS)
            assertTrue(texts("Processing · Encoding 50%").isEmpty())
            assertTrue(texts("Processing · Encoding 75%").isEmpty())
        }

    @Test
    fun `on a phone the overlay goes through every playback state`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            val fake = showPlayer(tv = false)
            assertTrue(spinnerShows(), "a spinner while the stream opens")
            capture("phone-opening")

            startPlaying(fake)
            assertEquals(null, playButton(), "as playback starts only the title shows")
            assertTrue(texts("Arrival").isNotEmpty(), "the title shows as playback starts")
            assertTrue(fake.session.playing, "the engine plays")
            capture("phone-playing")

            idle(HUD_TIMEOUT_MS)
            assertEquals(null, playButton(), "the HUD hides after a while")
            assertTrue(texts("Arrival").isEmpty(), "the title hides with the HUD")
            capture("phone-controls-hidden")

            tapVideo()
            assertEquals("Pause", playButton(), "a tap brings the HUD back")
            capture("phone-controls-shown")

            tap("Pause")
            assertEquals("Play", playButton(), "paused, it offers play")
            assertFalse(fake.session.playing, "the engine pauses")
            capture("phone-paused")

            tap("Play")
            assertTrue(fake.session.playing, "the engine plays again")
            fake.session.buffering(true)
            idle(TICK_MS)
            assertTrue(spinnerShows(), "a spinner while the engine buffers")
            capture("phone-buffering")
            fake.session.buffering(false)

            scrub(from = 0.5f, to = 0.75f)
            capture("phone-seeking")
            release()
            // The track starts and ends a thumb's inset (10 dp) inside the seeker, which moves 75% of it by a little.
            val seek = fake.session.seeks.single()
            assertTrue(
                abs(seek - DURATION_MS * 3 / 4) <= DURATION_MS / 50,
                "the video follows the seeker to where it was let go, 75% in: $seek",
            )

            tap("Pause")
            val failed = fake.session
            failed.fail()
            idle(TICK_MS)
            assertTrue(texts("Can't reach the server").isNotEmpty(), "the failure shows")
            assertTrue(texts("Try now").isNotEmpty(), "with a way to try again at once")
            capture("phone-error")

            onNodeWithText("Try now").performClick()
            waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.session !== failed }
            fake.session.ready(DURATION_MS)
            idle(TICK_MS)
            assertFalse(fake.session.playing, "a manual retry preserves pause")
        }

    @Test
    fun `a format the device can't decode is named once a second try fails on it too`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            val fake = showPlayer(tv = false)
            val unsupported = "This device can't play the video's format"
            val first = fake.session
            first.failToDecode()
            idle(TICK_MS)
            onNodeWithText("Playback stopped").assertExists()

            onNodeWithText("Try now").performClick()
            waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.session !== first }
            val second = fake.session
            second.failToDecode()
            idle(TICK_MS)
            onNodeWithText(unsupported).assertExists()
            capture("phone-format")

            onNodeWithText("Try now").performClick()
            waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.session !== second }
            fake.session.ready(DURATION_MS)
            idle(TICK_MS)
            assertTrue(texts(unsupported).isEmpty(), "the error clears once it plays")
        }

    @Test
    fun `retry keeps the failure position and play intent when a replacement is too short`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            lateinit var session: PlayerSession
            val fake = showPlayer(tv = false, request = ARRIVAL.copy(startPositionSeconds = START_MS / 1_000.0)) {
                session = it
                PlayerExtras.None
            }
            fake.session.ready(DURATION_MS)
            idle(TICK_MS)
            assertEquals(START_MS, fake.session.startedAtMs)

            val failed = fake.session
            val failurePosition = START_MS + 30_000L
            failed.advance(failurePosition - START_MS)
            idle(TICK_MS)
            failed.fail()
            idle(TICK_MS)
            onNodeWithText("Try now").performClick()
            waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.session !== failed }
            val short = fake.session
            short.ready(START_MS / 2)
            waitUntil("the missed seek schedules another retry", timeoutMillis = 30_000) { session.retryAtMs != null }
            assertFalse(short.playing)
            onNodeWithText("Playback stopped").assertExists()

            onNodeWithText("Try now").performClick()
            waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.session !== short }
            fake.session.ready(DURATION_MS)
            idle(TICK_MS)

            assertEquals(listOf(failurePosition), fake.session.seeks)
            assertEquals(failurePosition, fake.session.startedAtMs)
            assertTrue(texts("Playback stopped").isEmpty(), "the error clears once the retry lands")
        }

    @Test
    fun `a restart during an open retry remembers the latest seek and pause`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            val storage = object : UiStateStorage {
                private var saved: String? = null

                override fun read(key: String) = saved

                override fun write(key: String, value: String, sequence: Long) {
                    saved = value
                }
            }
            val key = "test-profile"
            val keeper = UiStateKeeper(storage, key)
            val retryStarted = CompletableDeferred<Unit>()
            val backend = object : PlayerBackend by FakeBackend {
                private var opens = 0

                override suspend fun open(videoId: String): PlayerStream {
                    if (opens++ == 0) return FakeBackend.open(videoId)
                    retryStarted.complete(Unit)
                    awaitCancellation()
                }
            }
            lateinit var session: PlayerSession
            val fake = showPlayer(tv = false, backend = backend) {
                session = it
                KeepPlayerState(keeper, ARRIVAL, it)
                PlayerExtras.None
            }
            startPlaying(fake)
            assertEquals(true, UiStateKeeper(storage, key).restored?.player?.playing)
            fake.session.fail()
            idle(TICK_MS)
            onNodeWithText("Try now").performClick()
            waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { retryStarted.isCompleted }

            val target = START_MS + 45_000L
            runOnIdle {
                session.seekTo(target)
                session.pause()
            }
            waitForIdle()
            runOnIdle { keeper.saveAndFreeze() }

            val restored = checkNotNull(UiStateKeeper(storage, key).takeRestoredPlayback())
            assertEquals(target / 1_000.0, restored.request.startPositionSeconds)
            assertTrue(restored.request.startPaused)
        }

    @Test
    fun `on a TV the overlay goes through every playback state`() =
        runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT, testTimeout = 6.minutes) {
            val fake = showPlayer(tv = true)
            assertTrue(spinnerShows(), "a spinner while the stream opens")
            capture("tv-opening")

            startPlaying(fake)
            assertEquals(null, playButton(), "as playback starts only the title shows")
            assertTrue(texts("Arrival").isNotEmpty(), "the title shows as playback starts")
            capture("tv-playing")

            idle(HUD_TIMEOUT_MS)
            assertEquals(null, playButton(), "the HUD hides after a while")
            assertTrue(texts("Arrival").isEmpty(), "the title hides with the HUD")
            capture("tv-controls-hidden")

            press(Key.DirectionUp)
            assertEquals("Pause", focusedLabel(), "Up brings the HUD with focus on its play button")
            capture("tv-controls-shown")

            press(Key.Enter)
            assertEquals("Play", focusedLabel(), "OK pauses")
            assertFalse(fake.session.playing)
            capture("tv-paused")

            press(Key.Enter)
            fake.session.buffering(true)
            idle(TICK_MS)
            assertTrue(spinnerShows(), "a spinner while the engine buffers")
            capture("tv-buffering")
            fake.session.buffering(false)

            back()
            press(Key.DirectionRight)
            assertEquals("Seek", focusedLabel(), "Right from the video focuses the seeker")
            assertEquals(null, playButton(), "and brings up only the timeline")
            press(Key.DirectionRight)
            capture("tv-seeking")
            idle(TV_SEEK_SETTLE_MS + TICK_MS)
            val seek = fake.session.seeks.last()
            assertTrue(seek > START_MS, "the video follows the seeker once the remote rests, to $seek")

            fake.session.fail()
            idle(TICK_MS)
            assertTrue(texts("Can't reach the server").isNotEmpty(), "the failure shows")
            assertTrue(texts("Try now").isEmpty(), "the remote's play button tries again; the card takes no focus")
            capture("tv-error")

            back()
            idle(TICK_MS)
            assertTrue(texts("Arrival").isEmpty(), "Back hides the title and controls during recovery")
            assertTrue(texts("Can't reach the server").isNotEmpty(), "the error remains visible")
        }

    @Test
    fun `on a TV Up then Back returns focus to the video and hides the HUD`() =
        runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT, testTimeout = 6.minutes) {
            var closed = 0
            val fake = showPlayer(tv = true, close = { closed++ })
            startPlaying(fake)
            idle(HUD_TIMEOUT_MS)
            assertEquals(null, playButton())

            press(Key.DirectionUp)
            assertEquals("Pause", focusedLabel(), "Up focuses the play button")

            back()
            assertNotEquals("Pause", focusedLabel(), "Back takes focus back to the video")
            assertEquals(0, closed, "the first Back does not close the player")
            assertEquals(null, playButton(), "and hides the HUD")
            assertTrue(fake.session.playing, "playback went on throughout")

            back()
            assertEquals(1, closed, "Back from the video closes the player")
        }

    @Test
    fun `on a TV the HUD hides on its own while a control has focus, and focus goes back to the video`() =
        runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT, testTimeout = 6.minutes) {
            val fake = showPlayer(tv = true)
            startPlaying(fake)
            press(Key.DirectionUp)
            assertEquals("Pause", focusedLabel(), "Up focuses the play button")

            idle(HUD_TIMEOUT_MS)
            assertEquals(null, playButton(), "the HUD hides while the video plays and nobody presses a key")
            assertNotEquals("Pause", focusedLabel(), "focus leaves the hidden play button")
            press(Key.DirectionUp)
            assertEquals("Pause", focusedLabel(), "focus was back on the video: Up goes to the play button again")
            assertTrue(fake.session.playing, "playback went on throughout")
        }

    @Test
    fun `the controls hide again after a seek`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            val fake = showPlayer(tv = false)
            startPlaying(fake)
            idle(HUD_TIMEOUT_MS)
            tapVideo()
            assertEquals("Pause", playButton(), "a tap shows the HUD")

            scrub(from = 0.5f, to = 0.6f)
            idle(HUD_TIMEOUT_MS)
            assertEquals("Pause", playButton(), "the HUD stays while the seeker is held")
            release()
            assertEquals(1, fake.session.seeks.size, "letting go seeks")

            idle(HUD_TIMEOUT_MS - 1_000)
            assertEquals("Pause", playButton(), "the HUD's timeout starts over once the seeker is let go")
            idle(1_500)
            assertEquals(null, playButton(), "then the HUD hides as usual")
            assertTrue(fake.session.playing, "playback went on throughout")
        }

    @Test
    fun `a swipe up from the seeker never seeks, while a sideways drag, a tap and a mouse do`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            val fake = showPlayer(tv = false)
            startPlaying(fake)
            idle(HUD_TIMEOUT_MS)
            tapVideo()
            // Someone bringing back the navigation bar: a finger lands on the seeker and heads up off it.
            touchSeeker {
                down(Offset(width * 0.3f, centerY))
                repeat(SWIPE_STEPS) { moveBy(Offset(width * 0.004f, -height * 0.4f)) }
                up()
            }
            // A flick whose only move past the touch slop is the one it lifts with.
            touchSeeker {
                down(Offset(width * 0.3f, centerY))
                updatePointerTo(0, Offset(width * 0.3f, -height * 2f))
                up()
            }
            // A drag the system takes over partway, as it does with its own gestures.
            touchSeeker {
                down(Offset(width * 0.25f, centerY))
                moveBy(Offset(width * 0.25f, 0f))
                cancel()
            }
            assertTrue(fake.session.seeks.isEmpty(), "swipes up and cancelled drags don't seek: ${fake.session.seeks}")

            touchSeeker {
                down(Offset(width * 0.25f, centerY))
                repeat(SWIPE_STEPS) { moveBy(Offset(width * 0.05f, -height * 0.05f)) }
                up()
            }
            assertNear(DURATION_MS / 2, fake.session.seeks.last(), "a sideways drag seeks to where it let go")
            touchSeeker { click(Offset(width * 0.25f, centerY)) }
            assertNear(DURATION_MS / 4, fake.session.seeks.last(), "a tap seeks to where it landed")
            // A mouse seeks from the press on, even heading up first, which on a touch screen would seek nothing.
            onNodeWithContentDescription("Seek").performMouseInput {
                moveTo(Offset(width * 0.25f, centerY))
                press()
                moveBy(Offset(0f, -height.toFloat()))
                moveBy(Offset(width * 0.5f, 0f))
                release()
            }
            waitForIdle()
            assertNear(DURATION_MS * 3 / 4, fake.session.seeks.last(), "a mouse drag seeks")
            assertEquals(3, fake.session.seeks.size, "one seek each for the drag, the tap and the mouse")
        }

    @Test
    fun `the timeline keeps clear of the system's gesture zone at the bottom edge`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            // A gesture-navigation phone with its bars hidden: nothing to draw around, but the system still takes a
            // swipe up from the bottom 32 dp, and the back gesture's zones along the sides.
            val hiddenBars = WindowInsets(0)
            val gestures = WindowInsets(left = 30.dp, bottom = 32.dp, right = 30.dp)
            var insets by mutableStateOf(hiddenBars)
            val fake = showPlayer(tv = false, insets = { insets })
            startPlaying(fake)
            idle(HUD_TIMEOUT_MS)
            tapVideo()
            val before = onNodeWithContentDescription("Seek").getBoundsInRoot()

            insets = playerInsets(hiddenBars, gestures)
            idle(TICK_MS)
            capture("phone-gesture-inset")
            val after = onNodeWithContentDescription("Seek").getBoundsInRoot()
            assertEquals(before.bottom - 32.dp, after.bottom, "the seeker moves up by the gesture zone")
            assertEquals(before.left, after.left, "and only up: the side zones leave it as wide as before")

            // With the bars showing, whichever is taller wins: three-button navigation's 48 dp bar, say.
            insets = playerInsets(WindowInsets(bottom = 48.dp), gestures)
            idle(TICK_MS)
            assertEquals(before.bottom - 48.dp, onNodeWithContentDescription("Seek").getBoundsInRoot().bottom)
        }

    private fun assertNear(expectedMs: Long, actualMs: Long, message: String) {
        // The track starts and ends a thumb's inset (10 dp) inside the seeker, which moves a seek a little.
        assertTrue(abs(actualMs - expectedMs) <= DURATION_MS / 50, "$message, near $expectedMs: $actualMs")
    }

    @Test
    fun `prolonged buffering retries from the stalled position without an engine error`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            val fake = showPlayer(tv = false)
            startPlaying(fake)
            val first = fake.session
            first.buffering(true)
            idle(5_000L)
            assertEquals(1, fake.engine.sessions.size)
            waitUntil("the stalled stream reopens", timeoutMillis = 30_000) { fake.session !== first }
            fake.session.ready(DURATION_MS)
            idle(TICK_MS)
            assertEquals(START_MS, fake.session.startedAtMs)
            assertTrue(fake.session.playing)
            assertFalse(spinnerShows())
        }

    @Test
    fun `waiting at the live edge and pausing during buffering never trigger a retry`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            lateinit var session: PlayerSession
            val fake = showPlayer(tv = false, backend = LiveBackend) {
                session = it
                PlayerExtras.None
            }
            val current = fake.session
            current.seekableMs = 0L..850_000L
            current.ready(0L)
            idle(TICK_MS)
            current.advance(849_000L)
            idle(TICK_MS)
            current.buffering(true)
            idle(18_000L)
            assertEquals(1, fake.engine.sessions.size)
            assertEquals(null, session.retryAtMs)
            current.seekableMs = 0L..900_000L
            idle(TICK_MS)
            runOnIdle { session.pause() }
            idle(18_000L)
            assertEquals(1, fake.engine.sessions.size)
            assertEquals(null, session.retryAtMs)
            assertFalse(current.playing)
        }

    private fun seedTwoEpisodes() {
        runBlocking {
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
    }

    @Test
    fun `the temporary live edge never preloads the next episode during startup or playback`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT, testTimeout = 6.minutes) {
            seedTwoEpisodes()
            val fake = showPlayer(
                tv = false,
                request = PlaybackRequest("show", "first", "first-video", "Show", subtitle = null),
                backend = LiveBackend,
                playNext = { error("The upload is still growing") },
            )
            val current = fake.session
            current.advance(2_060_000L)
            current.ready(0L)
            idle(TICK_MS)
            current.seekableMs = 0L..2_075_000L
            idle(2_000L)
            assertEquals(listOf(0L), current.seeks)
            assertEquals(1, fake.engine.sessions.size)
            current.advance(2_060_000L)
            idle(2_000L)
            assertEquals(1, fake.engine.sessions.size)
            assertTrue(onAllNodesWithTag(NEXT_EPISODE_TAG).fetchSemanticsNodes().isEmpty())
        }

    @Test
    fun `Down and OK advance to the next episode on TV without an outro marker`() =
        runDesktopComposeUiTest(TV_WIDTH, TV_HEIGHT, testTimeout = 6.minutes) {
            seedTwoEpisodes()
            var advanced: PlaybackRequest? = null
            val fake = showPlayer(
                tv = true,
                request = PlaybackRequest(
                    "show",
                    "first",
                    "first-video",
                    "Show",
                    subtitle = null,
                    startPositionSeconds = (DURATION_MS - 10_000) / 1_000.0,
                    startPaused = true,
                ),
                playNext = { advanced = it },
            )
            val current = fake.session
            current.ready(DURATION_MS)
            idle(TICK_MS)
            assertTrue(current.seeks.contains(DURATION_MS - 10_000), "playback sought into the credits")
            // The episode is available, but we resumed past the first few seconds of the credits.
            waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.engine.sessions.size == 2 }
            assertTrue(onAllNodesWithTag(NEXT_EPISODE_TAG).fetchSemanticsNodes().isEmpty())
            press(Key.DirectionDown)
            onNodeWithTag(NEXT_EPISODE_TAG).assertIsFocused()
            press(Key.Enter)
            assertEquals("second-video", advanced?.videoId)
        }

    private fun DesktopComposeUiTest.showPlayer(
        tv: Boolean,
        close: () -> Unit = {},
        request: PlaybackRequest = ARRIVAL,
        processing: MutableStateFlow<List<ConnectVideoProcessing>>? = null,
        backend: PlayerBackend = FakeBackend,
        playNext: ((PlaybackRequest) -> Unit)? = null,
        insets: () -> WindowInsets = { WindowInsets(0) },
        extras: @Composable (PlayerSession) -> PlayerExtras = { PlayerExtras.None },
    ): FakePlayer {
        val fake = FakePlayer()
        val player = @Composable {
            fake.dispatcher = rememberCoroutineScope().coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
            PlayerScreen(
                request = request,
                processing = processing,
                store = store,
                backend = backend,
                hostScope = scope,
                window = PageWindow,
                close = close,
                newPlayer = fake::newPlayer,
                extras = extras,
                playNext = playNext,
                insets = insets(),
            )
        }
        setContent {
            if (tv) TvRemoteScope(remote, onExit = close) { player() } else player()
        }
        // The session reads the saved position off the main thread before it opens the stream.
        waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.engine.sessions.isNotEmpty() }
        waitForIdle()
        return fake
    }

    /** The stream opens two hours long and plays from twelve minutes in. */
    private fun DesktopComposeUiTest.startPlaying(fake: FakePlayer) {
        fake.session.ready(DURATION_MS)
        fake.session.advance(START_MS)
        idle(TICK_MS)
    }

    private fun DesktopComposeUiTest.idle(ms: Long) {
        mainClock.advanceTimeBy(ms)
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

    /** A tap on the middle of the video, which counts once a double tap (a seek) can no longer follow. */
    private fun DesktopComposeUiTest.tapVideo() {
        onRoot().performTouchInput { click(center) }
        idle(TICK_MS)
    }

    private fun ComposeUiTest.tap(label: String) {
        onNodeWithContentDescription(label).performClick()
        waitForIdle()
    }

    /** Puts a finger on the seeker at [from] of its width and drags it to [to], without letting go yet. */
    private fun ComposeUiTest.scrub(from: Float, to: Float) {
        onNodeWithContentDescription("Seek").performTouchInput {
            down(Offset(width * from, centerY))
            moveTo(Offset(width * to, centerY))
        }
        waitForIdle()
    }

    private fun ComposeUiTest.touchSeeker(gesture: TouchInjectionScope.() -> Unit) {
        onNodeWithContentDescription("Seek").performTouchInput(gesture)
        waitForIdle()
    }

    private fun ComposeUiTest.release() {
        onNodeWithContentDescription("Seek").performTouchInput { up() }
        waitForIdle()
    }

    private fun ComposeUiTest.spinnerShows(): Boolean =
        onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).fetchSemanticsNodes().isNotEmpty()

    /** The play button's label ("Play" or "Pause"), or null while the HUD is hidden. */
    private fun ComposeUiTest.playButton(): String? = listOf("Pause", "Play").firstOrNull {
        onAllNodesWithContentDescription(it).fetchSemanticsNodes().isNotEmpty()
    }

    private fun ComposeUiTest.texts(text: String) = onAllNodesWithText(text).fetchSemanticsNodes()

    private fun ComposeUiTest.focusedLabel(): String =
        onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.label().orEmpty()

    private fun SemanticsNode.label(): String = config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
        ?: config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()

    private fun ComposeUiTest.capture(name: String) {
        val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(screenshots, "$name.png").writeBytes(checkNotNull(png).bytes)
    }

    private object LiveBackend : PlayerBackend by FakeBackend {
        override suspend fun open(videoId: String) = PlayerStream("fake://$videoId.m3u8", liveDurationSeconds = 0.0)
    }

    private object FakeBackend : PlayerBackend {
        override suspend fun open(videoId: String) = PlayerStream("fake://$videoId.m3u8")
    }

    /** A page that is the whole screen already, as on a phone or a TV. */
    private object PageWindow : PlayerWindow {
        override val isFullscreen = false
        override val canFullscreen = false
        override val fullscreenTransitions: Flow<FullscreenTransition> = emptyFlow()
        override val pointer: Flow<PointerActivity> = emptyFlow()

        override fun setFullscreen(fullscreen: Boolean) = Unit

        override fun hideCursorUntilMouseMoves() = Unit
    }

    private companion object {
        const val PHONE_WIDTH = 915
        const val PHONE_HEIGHT = 412
        const val TV_WIDTH = 960
        const val TV_HEIGHT = 540
        const val DURATION_MS = 2 * 60 * 60 * 1_000L
        const val START_MS = 12 * 60 * 1_000L
        const val HUD_TIMEOUT_MS = 3_500L
        const val TICK_MS = 300L
        const val SWIPE_STEPS = 5
        const val OPEN_TIMEOUT_MS = 10_000L
        val ARRIVAL = PlaybackRequest(
            titleId = "0195a000-0000-7000-8000-000000000001",
            videoId = "0195a000-0000-7000-8000-000000000002",
            title = "Arrival",
            episodeId = null,
            subtitle = null,
        )
    }
}
