package quay.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerSurface
import dev.nucleusframework.window.tao.TextureView
import dev.nucleusframework.window.tao.TextureViewController
import dev.nucleusframework.window.tao.TextureViewSource
import java.lang.reflect.Method
import java.util.Locale

/**
 * Nucleus keeps its texture sink file-private; its getters are the only way to draw the video
 * without the stock cue layer. Null if a Nucleus update moves them, in which case the stock surface
 * (and its subtitles) takes over.
 */
private val textureSink: Pair<Method, Method>? by lazy {
    runCatching {
        val sink = Class.forName("dev.nucleusframework.mediaplayer.TextureViewSink")
        sink.getMethod("getSource") to sink.getMethod("getController")
    }.getOrNull()
}

internal actual val playerOwnsSubtitles: Boolean get() = textureSink != null

@OptIn(InternalMediaPlayerApi::class)
@Composable
internal actual fun PlayerVideoSurface(player: VideoPlayerState, contentScale: ContentScale, modifier: Modifier) {
    val access = textureSink
    if (access == null) {
        VideoPlayerSurface(player, modifier, contentScale = contentScale)
        return
    }
    val output = player.playback.videoOutput
    val source = output?.let { access.first.invoke(it) as? TextureViewSource }
    val controller = output?.let { access.second.invoke(it) as? TextureViewController }
    if (source != null && player.hasMedia) {
        TextureView(source, modifier, controller, FilterQuality.Low, contentScale, Alignment.Center)
    }
}

internal actual fun displayLanguage(tag: String): String = Locale.forLanguageTag(tag).displayLanguage
