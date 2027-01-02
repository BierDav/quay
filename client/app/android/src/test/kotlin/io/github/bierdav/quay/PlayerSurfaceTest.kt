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

/** Which view the player draws on: only a SurfaceView lets a TV switch to HDR, only a TextureView has the glow. */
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

    private fun videoView(tv: Boolean, hdr: Boolean): View? {
        val inflater = LayoutInflater.from(RuntimeEnvironment.getApplication())
        return (inflater.inflate(playerSurfaceLayout(tv, hdr), null) as PlayerView).videoSurfaceView
    }
}
