package quay.ui.player

import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** What the player says when the device can't decode a video. */
@OptIn(ExperimentalTestApi::class)
class PlayerFormatTest {
    private val bed = PlayerTestBed()

    @AfterTest
    fun tearDown() = bed.close()

    @Test
    fun `a format the device can't decode is named once a second try fails on it too`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT, testTimeout = 6.minutes) {
            val fake = bed.show(this, atMs = START_MS)
            fake.session.failToDecode()
            bed.play(this, fake, SETTLE_MS)
            assertTrue(says("Playback stopped"), "a single codec error can pass")
            assertFalse(says(UNSUPPORTED))

            tryNow(fake)
            fake.session.failToDecode()
            bed.play(this, fake, SETTLE_MS)
            assertTrue(says(UNSUPPORTED), "the second in a row")
            bed.capture(this, "desktop-format")

            tryNow(fake)
            fake.session.ready(PlayerTestBed.DURATION_MS)
            bed.await(this, "the error clears once it plays") { !says(UNSUPPORTED) }
        }

    private fun DesktopComposeUiTest.tryNow(fake: FakePlayer) {
        val failed = fake.session
        onNodeWithText("Try now").performClick()
        bed.await(this, "another try") { fake.session !== failed }
    }

    private fun DesktopComposeUiTest.says(text: String) = onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private companion object {
        const val UNSUPPORTED = "This device can't play the video's format"
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val START_MS = 60_000L

        /** Less than the first pause before the player tries again by itself. */
        const val SETTLE_MS = 500L
    }
}
