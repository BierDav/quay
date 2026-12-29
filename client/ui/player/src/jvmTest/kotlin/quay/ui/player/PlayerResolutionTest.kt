package quay.ui.player

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TrackType
import kotlinx.coroutines.CompletableDeferred
import quay.data.model.Resolution
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Choosing the video's resolution in the playback settings, on a player that can be held to one and one that can't. */
@OptIn(ExperimentalTestApi::class)
class PlayerResolutionTest {
    private val bed = PlayerTestBed()

    @AfterTest
    fun tearDown() = bed.close()

    @Test
    fun `each resolution is offered once, by its name, and holds the player until Auto`() = player {
        val fake = open(this)
        assertEquals(listOf("Auto", "Full HD", "HD"), offered())
        onNodeWithText("Auto").assertIsSelected()
        bed.capture(this, "desktop-resolution")

        choose(fake, "Full HD")
        onNodeWithText("Full HD").assertIsSelected()
        choose(fake, "HD")
        choose(fake, "Auto")
        onNodeWithText("Auto").assertIsSelected()
        assertEquals(listOf("v:2", "v:0", "any video"), fake.shown.choices)
        assertEquals(1, fake.engine.sessions.size, "the stream stayed open")
    }

    @Test
    fun `the choice and the chosen sound hold in a stream opened again after an error`() = player {
        val fake = open(this)
        choose(fake, "HD")
        press(Key.Escape)
        bed.play(this, fake, 500)
        tapVideo()
        tap("Audio and subtitles")
        bed.play(this, fake, 500)
        onNodeWithText("German", substring = true).performClick()
        bed.play(this, fake, 100)
        assertEquals(listOf("v:0", "a:1"), fake.shown.choices)

        fake.shown.fail()
        bed.play(this, fake, RETRY_MS)
        bed.await(this, "another try") { fake.engine.sessions.size == 2 }
        val again = fake.session
        // The browser's player knows the tracks before it can take a choice of them.
        again.tracks(TRACKS)
        bed.play(this, fake, 300)
        assertEquals(emptyList(), again.choices)
        again.ready(PlayerTestBed.DURATION_MS)
        bed.play(this, fake, 300)
        assertEquals(listOf("a:1", "v:0"), again.choices)
    }

    @Test
    fun `a slow connection gets the time it takes to load the chosen resolution`() =
        // A minute is thousands of frames, so there is little to draw in each.
        runDesktopComposeUiTest(width = 160, height = 90, testTimeout = 6.minutes) {
            val fake = bed.show(this, START_MS)
            fake.shown.tracks(TRACKS)
            bed.play(this, fake, 300)
            runOnIdle { bed.playback.selectResolution(Resolution.FULL_HD) }
            fake.shown.buffering(true)
            mainClock.advanceTimeBy(40_000)
            assertEquals(1, fake.engine.sessions.size, "it still waits for the picture")
            mainClock.advanceTimeBy(25_000)
            bed.await(this, "another try") { fake.engine.sessions.size == 2 }
        }

    @Test
    fun `a player that can't be held to one opens the video again in it, where it was`() = player {
        val fake = open(this, SeparateBackend())
        choose(fake, "Full HD")
        bed.await(this, "the stream in Full HD") { fake.engine.sessions.size == 2 }
        val full = fake.session
        assertEquals("fake://full.m3u8?start=${bed.playback.positionMs}", full.uri)
        assertEquals(listOf("Auto", "Full HD", "HD"), offered(), "the choice stays while it opens")
        assertTrue(bed.playback.positionMs in START_MS..START_MS + 2_000, "it shows where it was")
        assertTrue(bed.playback.status.showsPause, "it plays on once it is open")
        assertEquals(emptyList(), fake.shown.choices, "the player was not told to pick a variant")

        full.ready(PlayerTestBed.DURATION_MS)
        full.tracks(TRACKS.filter { it.height != 536 })
        bed.play(this, fake, 1_000)
        assertTrue(full.seeks.last() in START_MS..START_MS + 2_000, "it stands at ${full.seeks}")
        assertTrue(full.playing)

        // Still in Full HD after an error, and in any again with Auto.
        full.fail()
        bed.play(this, fake, RETRY_MS)
        bed.await(this, "another try") { fake.engine.sessions.size == 3 }
        assertEquals("fake://full.m3u8", fake.session.uri.substringBefore('?'))
        fake.session.ready(PlayerTestBed.DURATION_MS)
        bed.play(this, fake, 1_000)
        choose(fake, "Auto")
        bed.await(this, "the stream with all") { fake.engine.sessions.size == 4 }
        assertEquals("fake://all.m3u8", fake.session.uri)
    }

    @Test
    fun `a seek while the video opens in another resolution goes there`() = player {
        val fake = open(this, SeparateBackend())
        choose(fake, "HD")
        press(Key.Escape)
        bed.await(this, "the stream in HD") { fake.engine.sessions.size == 2 }
        press(Key.DirectionRight)
        bed.await(this, "it opens there") { fake.engine.sessions.size == 3 }
        fake.session.ready(PlayerTestBed.DURATION_MS)
        bed.play(this, fake, 1_000)
        assertTrue(fake.session.seeks.last() >= START_MS + 10_000, "it stands at ${fake.session.seeks}")
    }

    @Test
    fun `a stream that becomes ready while the next one opens doesn't undo the choice`() = player {
        val backend = SeparateBackend()
        val fake = open(this, backend)
        choose(fake, "Full HD")
        bed.await(this, "the stream in Full HD") { fake.engine.sessions.size == 2 }
        val full = fake.session
        val held = CompletableDeferred<Unit>().also { backend.held = it }
        choose(fake, "HD")
        full.ready(PlayerTestBed.DURATION_MS)
        full.tracks(TRACKS.filter { it.height != 536 })
        bed.play(this, fake, 300)
        assertEquals(listOf("Auto", "Full HD", "HD"), offered())
        onNodeWithText("HD").assertIsSelected()

        held.complete(Unit)
        bed.await(this, "the stream in HD") { fake.engine.sessions.size == 3 }
        assertEquals("fake://hd.m3u8", fake.session.uri.substringBefore('?'))
    }

    @Test
    fun `sound chosen while the video opens in another resolution plays in that one`() = player {
        val backend = SeparateBackend()
        val fake = open(this, backend)
        val held = CompletableDeferred<Unit>().also { backend.held = it }
        choose(fake, "HD")
        runOnIdle { bed.playback.selectTrack(bed.playback.tracks.first { it.language == "de" }) }
        fake.shown.tracks(TRACKS.map { if (it.type == TrackType.AUDIO) it.copy(selected = it.id == "a:1") else it })
        bed.play(this, fake, 300)

        held.complete(Unit)
        bed.await(this, "the stream in HD") { fake.engine.sessions.size == 2 }
        fake.session.ready(PlayerTestBed.DURATION_MS)
        fake.session.tracks(TRACKS.filter { it.height != 804 })
        bed.play(this, fake, 300)
        assertEquals(listOf("a:1"), fake.session.choices)
    }

    @Test
    fun `a choice before the video reached where it resumes opens it there`() = player {
        // Until a video still being made says what exists of it, it plays from its start, muted.
        bed.durationMs = 0
        val backend = SeparateBackend(liveDurationSeconds = PlayerTestBed.DURATION_MS / 1_000.0)
        val fake = bed.show(this, START_MS, backend = backend)
        fake.shown.tracks(TRACKS)
        bed.play(this, fake, 500)
        assertEquals(emptyList(), fake.shown.seeks)
        // Not in the settings: the player waits 10 real seconds for that, whatever the test's clock says.
        runOnIdle { bed.playback.selectResolution(Resolution.FULL_HD) }
        bed.await(this, "the stream in Full HD") { fake.engine.sessions.size == 2 }
        assertEquals("fake://full.m3u8?start=$START_MS", fake.session.uri)
    }

    @Test
    fun `there is no choice with one resolution, or while a Cast device plays the video`() {
        player {
            open(this, tracks = TRACKS.filter { it.height != 536 })
            assertEquals(emptyList(), offered())
        }
        val casting = object : PlayerExtras {
            override val elsewhere = PlayerElsewhere({ "Playing on TV" }, Icons.Rounded.CastConnected, playing = true)
        }
        player {
            open(this, extras = casting)
            assertEquals(emptyList(), offered())
        }
    }

    @Test
    fun `a TV's remote reaches the resolutions like the other settings`() = player(tv = true) {
        val fake = bed.show(this, atMs = START_MS, tv = true)
        fake.shown.tracks(TRACKS)
        bed.play(this, fake, 300)
        press(Key.DirectionUp)
        bed.play(this, fake, 300)
        var presses = 0
        while (focusedLabel() != "Playback settings" && presses++ < MAX_PRESSES) press(Key.DirectionRight)
        press(Key.Enter)
        bed.play(this, fake, 500)
        presses = 0
        while (focusedText() !in RESOLUTIONS && presses++ < MAX_PRESSES) press(Key.DirectionDown)
        presses = 0
        while (focusedText() != "HD" && presses++ < MAX_PRESSES) press(Key.DirectionRight)
        press(Key.Enter)
        bed.play(this, fake, 500)
        assertEquals("HD", focusedText(), "focus stays on the choice")
        onNodeWithText("HD").assertIsSelected()
        assertEquals(listOf("v:0"), fake.shown.choices)
        bed.capture(this, "tv-resolution")
    }

    /** Opens the settings while the video plays with [tracks]. */
    private fun open(
        test: DesktopComposeUiTest,
        backend: PlayerBackend? = null,
        tracks: List<MediaTrack> = TRACKS,
        extras: PlayerExtras = PlayerExtras.None,
    ): FakePlayer = with(test) {
        val fake = if (backend == null) {
            bed.show(this, START_MS, extras = extras)
        } else {
            bed.show(this, START_MS, backend = backend, extras = extras)
        }
        fake.shown.tracks(tracks)
        tapVideo()
        tap("Playback settings")
        bed.play(this, fake, 500)
        assertFalse(onAllNodesWithText("Speed").fetchSemanticsNodes().isEmpty(), "the settings are open")
        fake
    }

    private fun DesktopComposeUiTest.choose(fake: FakePlayer, resolution: String) {
        onNodeWithText(resolution).performClick()
        bed.play(this, fake, 100)
    }

    private fun DesktopComposeUiTest.offered() =
        RESOLUTIONS.flatMap { name -> onAllNodesWithText(name).fetchSemanticsNodes().map { name } }

    private fun DesktopComposeUiTest.focusedText() = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.config
        ?.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }

    private fun player(tv: Boolean = false, test: suspend DesktopComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(if (tv) 960 else 1280, if (tv) 540 else 720, testTimeout = 6.minutes, block = test)

    /** As the Mac's: a master playlist for each resolution, beside the one with all. */
    private class SeparateBackend(private val liveDurationSeconds: Double? = null) : PlayerBackend {
        /** While set, the server only hands out the next stream once this completes. */
        var held: CompletableDeferred<Unit>? = null

        override suspend fun open(videoId: String): PlayerStream {
            held?.await()
            return PlayerStream(
                "fake://all.m3u8",
                liveDurationSeconds = liveDurationSeconds,
                resolutions = mapOf(
                    Resolution.HD to { startMs -> "fake://hd.m3u8?start=$startMs" },
                    Resolution.FULL_HD to { startMs -> "fake://full.m3u8?start=$startMs" },
                ),
            )
        }
    }

    private companion object {
        const val START_MS = 60_000L

        /** By then a stream that failed was tried again. */
        const val RETRY_MS = 5_000L
        const val MAX_PRESSES = 8
        val RESOLUTIONS = listOf("Auto", "4K", "2K", "Full HD", "HD", "SD")

        /** A film cut to its picture, listed with stereo sound and again with surround sound. */
        val TRACKS = listOf(
            MediaTrack("v:0", TrackType.VIDEO, width = 1280, height = 536, bitrate = 1_500_000, selected = true),
            MediaTrack("v:1", TrackType.VIDEO, width = 1280, height = 536, bitrate = 1_900_000),
            MediaTrack("v:2", TrackType.VIDEO, width = 1920, height = 804, bitrate = 7_000_000),
            MediaTrack("v:3", TrackType.VIDEO, width = 1920, height = 804, bitrate = 7_400_000),
            MediaTrack("a:0", TrackType.AUDIO, language = "en", selected = true),
            MediaTrack("a:1", TrackType.AUDIO, language = "de"),
        )
    }
}
