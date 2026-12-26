package quay.desktop.player

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.window.tao.NativeView
import dev.nucleusframework.window.tao.NucleusPlatformView
import quay.desktop.MacNative
import quay.desktop.pip.MacPip
import quay.desktop.pip.nativeSessionId
import quay.ui.player.VideoZoom

/** Reading videoOutput observes a replacement stream even when the VideoPlayerState stays the same. */
@OptIn(InternalMediaPlayerApi::class)
internal fun macVideoSession(player: VideoPlayerState): Long? {
    if (!MacNative.loaded || !player.hasMedia || player.playback.videoOutput == null) return null
    return player.nativeSessionId()
}

/** The target dimension fills the window by cropping only when fitting would leave bars on that axis. */
internal fun VideoZoom.cropsVideo(videoAspect: Float?, windowAspect: Float): Boolean = when (this) {
    VideoZoom.FIT -> false
    VideoZoom.SCREEN -> true
    VideoZoom.WIDTH -> videoAspect != null && videoAspect < windowAspect
    VideoZoom.HEIGHT -> videoAspect != null && videoAspect > windowAspect
}

private class MacVideoView(override val nsViewHandle: Long) : NucleusPlatformView.NsView {
    override fun dispose() = MacPip.releaseVideoView(nsViewHandle)
}

/** The native host detaches the view before calling dispose. A new stream must get a new layer. */
@Composable
internal fun MacVideoSurface(
    sessionId: Long,
    aspect: Float?,
    zoom: VideoZoom,
    modifier: Modifier = Modifier,
    fallback: @Composable () -> Unit,
) {
    key(sessionId) {
        val handle = remember { MacPip.createVideoView(sessionId) }
        if (handle == 0L) {
            fallback()
        } else {
            BoxWithConstraints(modifier) {
                val windowAspect = constraints.maxWidth.toFloat() / constraints.maxHeight.coerceAtLeast(1)
                val fill = zoom.cropsVideo(aspect, windowAspect)
                NativeView(
                    factory = { MacVideoView(handle) },
                    modifier = Modifier.fillMaxSize(),
                    update = { MacPip.setVideoFill(handle, fill) },
                )
            }
        }
    }
}
