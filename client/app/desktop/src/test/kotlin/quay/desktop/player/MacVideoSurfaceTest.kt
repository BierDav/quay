package quay.desktop.player

import quay.ui.player.VideoZoom
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MacVideoSurfaceTest {
    @Test
    fun `a wide movie fills the width when fitted and crops to fill the height`() {
        assertFalse(VideoZoom.WIDTH.cropsVideo(2.4f, 1.6f))
        assertTrue(VideoZoom.HEIGHT.cropsVideo(2.4f, 1.6f))
    }

    @Test
    fun `a narrow movie fills the height when fitted and crops to fill the width`() {
        assertTrue(VideoZoom.WIDTH.cropsVideo(1.33f, 1.6f))
        assertFalse(VideoZoom.HEIGHT.cropsVideo(1.33f, 1.6f))
    }

    @Test
    fun `fit and fill work before the video dimensions arrive`() {
        assertFalse(VideoZoom.FIT.cropsVideo(null, 1.6f))
        assertTrue(VideoZoom.SCREEN.cropsVideo(null, 1.6f))
        assertFalse(VideoZoom.WIDTH.cropsVideo(null, 1.6f))
        assertFalse(VideoZoom.HEIGHT.cropsVideo(null, 1.6f))
    }
}
