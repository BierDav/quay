package quay.ui.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.TV_SUBTITLE_WIDTH_DP
import quay.ui.shared.tv.TV_WIDTH_DP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How large subtitles are on a 1080p screen, in pixels. */
@OptIn(ExperimentalTestApi::class)
class SubtitleSizeTest {
    @Test
    fun `on a TV they keep their size whatever the pages have`() {
        val large = subtitle(WIDTH / TV_SUBTITLE_WIDTH_DP, tv = true)
        assertTrue(large.height > 36, "a line of 18 sp, of two pixels each, is $large")
        assertEquals(large, subtitle(WIDTH / TV_WIDTH_DP, tv = true))
    }

    @Test
    fun `elsewhere they are as large as the window's other text`() {
        val desktop = subtitle(1f, tv = false)
        val retina = subtitle(2f, tv = false)
        assertEquals(desktop.height * 2f, retina.height.toFloat(), 2f)
        assertEquals(retina, subtitle(WIDTH / TV_SUBTITLE_WIDTH_DP, tv = true), "the TV's size is that of 960 dp")
    }

    /** The size of a line without its background, where a dp has [density] pixels. */
    private fun subtitle(density: Float, tv: Boolean): IntSize {
        var size = IntSize.Zero
        runDesktopComposeUiTest(WIDTH, 1080) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(density), LocalTvMode provides tv) {
                    Subtitle(listOf(LINE), TextStyle(fontSize = 18.sp), Color.Black)
                }
            }
            size = onNodeWithText(LINE).fetchSemanticsNode().size
        }
        return size
    }

    private companion object {
        const val WIDTH = 1920
        const val LINE = "The last ferry leaves at nine."
    }
}
