package quay.ui.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The SkipDB tools beside the time: setting a skip, trying it out, saving it and contributing it. */
@OptIn(ExperimentalTestApi::class)
class PlayerSkipToolsTest {
    private val bed = PlayerTestBed()

    @AfterTest
    fun tearDown() = bed.close()

    @Test
    fun `the tools are there once the profile turned them on in the playback settings`() = player {
        val fake = bed.show(this, atMs = START_MS)
        tapVideo()
        assertTrue(!shows(START), "off by default")
        tap("Playback settings")
        bed.play(this, fake, 500)
        for (label in listOf("Autoplay", "SkipDB tools")) onAllNodesWithText(label).fetchSemanticsNodes().single()
        assertTrue(onAllNodesWithText("Next episode").fetchSemanticsNodes().isEmpty())
        fun top(label: String) = onNodeWithText(label).fetchSemanticsNode().boundsInRoot.top
        assertEquals(top("Fit"), top("Fill screen"), "video sizes fit on one line")
        assertEquals(top("0.75×"), top("2.0×"), "speeds fit on one line")
        bed.capture(this, "desktop-settings")
        onAllNodes(isToggleable())[1].performClick()
        bed.await(this, "the server has it") { bed.requests.isNotEmpty() }
        assertEquals("""PUT /v1/me/settings {"skipTools":true}""", bed.requests.single())
        press(Key.Escape)
        bed.play(this, fake, 500)
        assertTrue(shows(START), "beside the time")
        bed.capture(this, "desktop-skip-tools")
    }

    @Test
    fun `an intro takes one press where another episode has one, and one more to save it`() = player {
        bed.settings(skipTools = true)
        bed.skip("intro", 20_000, 110_000, video = "video-2")
        val fake = bed.show(this, atMs = START_MS)
        tapVideo()
        tap(START)
        // Marked, with its end as far on as in the other episode, it plays from just before to just after.
        val start = seekAfter(fake, 100) + TRY_LEAD_MS
        assertTrue(abs(start - START_MS) < 2_000, "it starts where the video was, $start")
        bed.play(this, fake, 700)
        bed.capture(this, "desktop-skip-trying")
        bed.play(this, fake, TRY_LEAD_MS)
        assertEquals(start + 90_000, fake.shown.seeks.last(), "skipped as it will be")
        bed.play(this, fake, TRY_TAIL_MS)
        assertTrue(fake.shown.playing, "and it plays on")
        assertTrue(!shows("Audio and subtitles"), "over nothing but the timeline")
        bed.capture(this, "desktop-skip-draft")

        tap("Save")
        bed.await(this, "it is saved") { onAllNodesWithText("Intro saved").fetchSemanticsNodes().isNotEmpty() }
        val times = """{"endSeconds":${(start + 90_000) / 1_000.0},"startSeconds":${start / 1_000.0}}"""
        assertEquals("PUT /v1/videos/video-1/markers/intro $times", bed.requests.single())
        onAllNodesWithText("Intro saved").fetchSemanticsNodes().single()
        val saved = runBlocking { bed.store.skips.of("video-1").first() }.single()
        assertEquals(start to start + 90_000, saved.startMs to saved.endMs, "in effect before sync brings it back")
    }

    @Test
    fun `without another episode to go by, the end is marked where the video gets to`() = player {
        bed.settings(skipTools = true)
        val fake = bed.show(this, atMs = START_MS)
        // Without having brought up the HUD, which the tools then do.
        press(Key.I)
        bed.play(this, fake, 300)
        assertTrue(shows(END), "one of the two is left")
        press(Key.O)
        onAllNodesWithText("Go to where the skip ends first.").fetchSemanticsNodes().single()
        repeat(6) { press(Key.DirectionRight) }
        bed.play(this, fake, 300)
        press(Key.O)
        val start = seekAfter(fake, 100) + TRY_LEAD_MS
        bed.play(this, fake, TRY_LEAD_MS + 200)
        val length = fake.shown.seeks.last() - start
        assertTrue(abs(length - 60_000) < 1_500, "a minute, where the six presses went, not $length")

        // Each change plays it again, once the nudging rests.
        tap("End later")
        tap("End later")
        bed.play(this, fake, 600 + TRY_LEAD_MS + 500)
        assertEquals(start + length + 1_000, fake.shown.seeks.last())
        tap("Start earlier")
        assertEquals(start - 500 - TRY_LEAD_MS, seekAfter(fake, 700))

        press(Key.Escape)
        bed.play(this, fake, 300)
        assertTrue(shows(START) && !shows("Save"), "Escape gives it up, not the player")
        assertTrue(bed.requests.isEmpty())
    }

    @Test
    fun `a late answer leaves the skip set since alone`() = player {
        bed.settings(skipTools = true)
        bed.skip("intro", 20_000, 110_000, video = "video-2")
        val fake = bed.show(this, atMs = START_MS)
        tapVideo()
        tap(START)
        bed.await(this, "its end is filled in") { shows("Save") }
        val answers = CompletableDeferred<Unit>().also { bed.answers = it }
        tap("Save")
        bed.await(this, "the server is asked") { bed.requests.isNotEmpty() }
        bed.await(this, "the editor shows that the save is pending") { shows("Saving…") }
        press(Key.Escape)
        press(Key.I)
        bed.await(this, "the next one is set") { shows("Try it") }
        answers.complete(Unit)
        bed.await(this, "the first is saved") { onAllNodesWithText("Intro saved").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(shows("Save"), "the next one is still being set")
    }

    @Test
    fun `given up while it is tried out, the video is paused as it was`() = player {
        bed.settings(skipTools = true)
        bed.skip("intro", 20_000, 110_000, video = "video-2")
        val fake = bed.show(this, atMs = START_MS)
        tapVideo()
        press(Key.Spacebar)
        assertTrue(!fake.shown.playing)
        tap(START)
        bed.await(this, "it is tried out") { fake.shown.playing }
        press(Key.Escape)
        assertTrue(!fake.shown.playing)
    }

    @Test
    fun `changed to another kind, a skip is only saved once the old one is gone`() = player {
        bed.settings(skipTools = true)
        bed.skip("intro", START_MS - 10_000, START_MS + 60_000, source = "manual")
        val fake = bed.show(this, atMs = START_MS)
        tapVideo()
        tap("Edit intro")
        tap("Intro, change what is skipped")
        bed.refused = HttpMethod.Delete
        tap("Save")
        bed.await(this, "it says so") {
            onAllNodesWithText("still there", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        bed.refused = null
        bed.play(this, fake, 100)
        tap("Save")
        bed.await(this, "it is saved") { onAllNodesWithText("Recap saved").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("DELETE /v1/videos/video-1/markers/intro", bed.requests.last())
    }

    @Test
    fun `what was skipped by hand is offered as a skip`() = player {
        bed.settings(skipTools = true)
        val fake = bed.show(this, atMs = START_MS)
        tapVideo()
        press(Key.DirectionRight)
        bed.play(this, fake, 300)
        assertTrue(shows(START), "ten seconds are nothing to skip")
        repeat(7) { press(Key.DirectionRight) }
        // Too far, and back.
        press(Key.DirectionLeft)
        bed.play(this, fake, 300)
        val offered = onAllNodesWithText("Always skip 01:00", substring = true).fetchSemanticsNodes()
        assertEquals(1, offered.size)
        bed.capture(this, "desktop-skip-suggestion")
        tap("Always skip 01:00 – 02:10")
        assertTrue(shows("Save"), "with both ends set")
        bed.play(this, fake, 1_000)
        assertTrue(fake.shown.seeks.last() < START_MS, "it is tried out")
    }

    @Test
    fun `credits run to the end, and set, they lead on to the next episode`() = player {
        bed.settings(skipTools = true)
        val fake = bed.show(this, atMs = CREDITS_MS)
        tapVideo()
        tap(START)
        assertTrue(shows("Credits, change what is skipped"))
        bed.play(this, fake, TRY_LEAD_MS + 1_000)
        assertTrue(!fake.shown.playing, "there is nothing after them to go on with")
        assertEquals(null, bed.advanced)
        bed.play(this, fake, 10_000)
        assertEquals(null, bed.advanced, "the next episode waits for the skip to be set")
        bed.capture(this, "desktop-skip-credits-draft")

        tap("Save")
        bed.await(this, "it is saved") { onAllNodesWithText("Credits saved").fetchSemanticsNodes().isNotEmpty() }
        bed.play(this, fake, 1_000)
        assertTrue(fake.shown.playing, "it plays on")
        assertTrue(tagged(NEXT_EPISODE_TAG).isNotEmpty(), "in what are the credits now")
        bed.play(this, fake, 5_000)
        assertEquals("video-2", bed.advanced?.videoId)
    }

    @Test
    fun `a contribution is saved first, and a refusal says why`() = player {
        bed.settings(skipTools = true)
        bed.skip("intro", 20_000, 110_000, video = "video-2")
        bed.contribution = HttpStatusCode.UnprocessableEntity to """{"detail":"SkipDB has this one already"}"""
        val fake = bed.show(this, atMs = START_MS)
        tapVideo()
        tap(START)
        bed.play(this, fake, 300)
        tap("Intro, change what is skipped")
        bed.play(this, fake, 300)
        assertTrue(shows("Recap, change what is skipped"))
        assertTrue(shows(END), "an intro's length says nothing about a recap's")
        repeat(3) { press(Key.DirectionRight) }
        tap(END)
        tap("Save and contribute to SkipDB")
        bed.await(this, "SkipDB refused") {
            onAllNodesWithText("SkipDB has this one already", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        bed.capture(this, "desktop-skip-refused")
        assertEquals(
            listOf("PUT /v1/videos/video-1/markers/recap", "POST /v1/videos/video-1/markers/recap/contribution"),
            bed.requests.map { it.substringBefore(" {") },
        )
        assertTrue(!shows("Save"), "there is nothing left to save")

        bed.contribution = HttpStatusCode.OK to """{"status":"pending"}"""
        tap("Save and contribute to SkipDB")
        bed.await(this, "SkipDB took it") { shows(START) || shows("Edit recap") }
        onAllNodesWithText("Saved, and SkipDB is reviewing it").fetchSemanticsNodes().single()
    }

    @Test
    fun `a skip set by hand can be changed and removed`() = player {
        bed.settings(skipTools = true)
        bed.skip("intro", START_MS - 5_000, START_MS + 60_000, source = "manual")
        val fake = bed.show(this, atMs = START_MS)
        tapVideo()
        tap("Edit intro")
        assertTrue(!shows("Save"), "nothing changed yet")
        bed.play(this, fake, 300)
        bed.capture(this, "desktop-skip-edit")
        tap("Remove skip")
        bed.await(this, "it is removed") { shows(START) }
        assertEquals("DELETE /v1/videos/video-1/markers/intro", bed.requests.single())
        assertTrue(tagged(SKIP_TAG).isEmpty(), "and no longer offered")
    }

    @Test
    fun `on a TV the same key marks a skip and tries it, and the next one saves it`() =
        runDesktopComposeUiTest(960, 540, testTimeout = 6.minutes) {
            bed.settings(skipTools = true)
            bed.skip("intro", 20_000, 110_000, video = "video-2")
            val fake = bed.show(this, atMs = START_MS, tv = true)
            bed.play(this, fake, 3_500)
            press(Key.DirectionUp)
            bed.play(this, fake, 300)
            for (key in listOf(Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight, Key.DirectionRight)) {
                if (focusedLabel() != START) press(key)
            }
            assertEquals(START, focusedLabel(), "the D-pad gets there")
            press(Key.DirectionRight)
            assertEquals(START, focusedLabel(), "and does not jump off the row's end")
            press(Key.Enter)
            bed.play(this, fake, 6_000)
            assertEquals("Try it", focusedLabel(), "and stays there")
            fun top(label: String) = onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot.top
            assertEquals(top("Try it"), top("Cancel"), "the editor fits on one line")
            bed.capture(this, "tv-skip-draft")
            press(Key.DirectionRight)
            assertEquals("Save", focusedLabel())

            bed.back(this)
            bed.play(this, fake, 300)
            assertTrue(!shows("Save") && shows("Seek"), "Back gives up the skip first")
        }

    @Test
    fun `a TV shows both timestamps and every action when editing long credits`() =
        runDesktopComposeUiTest(960, 540, testTimeout = 6.minutes) {
            bed.durationMs = 2 * 60 * 60_000L
            bed.settings(autoplay = false, skipTools = true)
            bed.skip("outro", bed.durationMs - 90_000, bed.durationMs, source = "manual")
            val fake = bed.show(this, atMs = bed.durationMs - 60_000, tv = true)
            press(Key.DirectionUp)
            bed.play(this, fake, 300)
            tap("Edit credits")
            tap("Start earlier")
            bed.play(this, fake, 300)
            bed.capture(this, "tv-skip-credits-edit")
            val first = onNodeWithContentDescription("Try it").fetchSemanticsNode().boundsInRoot
            val last = onNodeWithContentDescription("Cancel").fetchSemanticsNode().boundsInRoot
            assertTrue(shows("Remove skip") && shows("Save") && shows("Save and contribute to SkipDB"))
            assertEquals(first.top, last.top)
            assertEquals(40f, last.width)
        }

    @Test
    fun `on a narrow TV the row follows focus through the editor and back`() =
        runDesktopComposeUiTest(680, 384, testTimeout = 6.minutes) {
            bed.settings(skipTools = true)
            bed.skip("intro", START_MS - 5_000, START_MS + 60_000, source = "manual")
            val fake = bed.show(this, atMs = START_MS, tv = true)
            press(Key.DirectionUp)
            bed.play(this, fake, 300)
            tap("Edit intro")
            bed.play(this, fake, 300)
            fun assertVisible(label: String) {
                bed.play(this, fake, 200)
                assertEquals(label, focusedLabel())
                val bounds = onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot
                assertTrue(bounds.width >= 40f, "$label is clipped to $bounds")
            }
            onNodeWithContentDescription("End later").performSemanticsAction(SemanticsActions.RequestFocus)
            assertVisible("End later")
            press(Key.Enter)
            assertVisible("End later")
            assertTrue(shows("Save"))
            press(Key.DirectionRight)
            assertVisible("Remove skip")
            press(Key.DirectionRight)
            assertVisible("Cancel")
            repeat(11) {
                press(Key.DirectionLeft)
                bed.play(this, fake, 100)
            }
            assertVisible("Try it")
        }

    @Test
    fun `a mouse over the seeker sees where it would land`() = player {
        val fake = bed.show(this, atMs = START_MS)
        tapVideo()
        onNodeWithContentDescription("Seek").performMouseInput { moveTo(Offset(width * .5f, centerY)) }
        bed.play(this, fake, 400)
        val picture = assertNotNull(tagged(THUMBNAIL_TAG).singleOrNull()).boundsInRoot
        assertEquals(WIDTH / 2f, picture.center.x, 1f)
        onAllNodesWithText("22:30").fetchSemanticsNodes().single()
        bed.capture(this, "desktop-seek-hover")
        assertEquals(1, fake.shown.seeks.size, "without seeking: it only resumed")

        onNodeWithContentDescription("Seek").performMouseInput { moveTo(Offset(2f, centerY)) }
        bed.play(this, fake, 100)
        assertEquals(8f, tagged(THUMBNAIL_TAG).single().boundsInRoot.left, 8f, "at the edge it stays on the screen")
    }

    /** The newest seek, [ms] from now. */
    private fun DesktopComposeUiTest.seekAfter(fake: FakePlayer, ms: Long): Long {
        bed.play(this, fake, ms)
        return fake.shown.seeks.last()
    }

    private fun player(test: suspend DesktopComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(WIDTH, 720, testTimeout = 6.minutes, block = test)

    private companion object {
        const val WIDTH = 1280
        const val START_MS = 60_000L
        const val CREDITS_MS = 43 * 60_000L
        const val START = "Skip starts here"
        const val END = "Ends here"
    }
}
