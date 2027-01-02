package io.github.bierdav.quay

import android.app.Application
import android.view.LayoutInflater
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/** Which view the player draws on: only a SurfaceView lets a TV switch to HDR. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [ROBOLECTRIC_SDK], application = Application::class)
class PlayerSurfaceTest {
    @Test
    fun `HDR on a TV plays on a SurfaceView`() {
        assertIs<SurfaceView>(videoView(tv = true, hdr = true))
    }

    @Test
    fun `everything else plays on a TextureView`() {
        assertIs<TextureView>(videoView(tv = true, hdr = false))
        assertIs<TextureView>(videoView(tv = false, hdr = true))
        assertIs<TextureView>(videoView(tv = false, hdr = false))
    }

    @Test
    fun `the glow samples both`() {
        assertNotNull(playerView(tv = true, hdr = true).createPhoneVideoGlow())
        assertNotNull(playerView(tv = true, hdr = false).createPhoneVideoGlow())
    }

    private fun videoView(tv: Boolean, hdr: Boolean): View? = playerView(tv, hdr).videoSurfaceView

    private fun playerView(tv: Boolean, hdr: Boolean): PlayerView {
        val inflater = LayoutInflater.from(RuntimeEnvironment.getApplication())
        return inflater.inflate(playerSurfaceLayout(tv, hdr), null) as PlayerView
    }
}
