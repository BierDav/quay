@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.ui.player

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.webgl.WebGLRenderTarget
import androidx.compose.ui.platform.webgl.rememberWebGLRenderTarget
import androidx.compose.ui.unit.IntSize
import dev.nucleusframework.mediaplayer.DefaultVideoPlayerState
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlinx.coroutines.channels.Channel
import org.khronos.webgl.WebGLRenderingContext
import org.khronos.webgl.WebGLTexture
import org.w3c.dom.HTMLVideoElement
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

// Nucleus's own surface draws its subtitle layer over the video; this draws the frames the same way
// (the session's detached <video> copied into a WebGL texture Compose draws) and leaves the subtitles
// to the player screen.
internal actual val playerOwnsSubtitles: Boolean get() = true

@OptIn(InternalMediaPlayerApi::class)
@Composable
internal actual fun PlayerVideoSurface(player: VideoPlayerState, contentScale: ContentScale, modifier: Modifier) {
    val element = (player as? DefaultVideoPlayerState)?.playback?.videoOutput as? HTMLVideoElement
    if (element != null && player.hasMedia) VideoTexture(element, contentScale, modifier)
}

/** The `<video>` element the browser session plays in, for picture in picture and Cast. */
@OptIn(InternalMediaPlayerApi::class)
fun PlayerSession.videoElement(): HTMLVideoElement? =
    (player as? DefaultVideoPlayerState)?.playback?.videoOutput as? HTMLVideoElement

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun VideoTexture(video: HTMLVideoElement, contentScale: ContentScale, modifier: Modifier = Modifier) {
    // The texture has the video's own pixel size: a frame is copied into it as is.
    var frameSize by remember(video) { mutableStateOf(IntSize(video.videoWidth, video.videoHeight)) }
    val target = rememberWebGLRenderTarget(frameSize.coerceAtLeastOne()) ?: return
    val wake = remember(video) { Channel<Unit>(Channel.CONFLATED) }
    DisposableEffect(video) {
        // A new frame stands still while paused once it is decoded: after a seek, a load, a resize.
        val listener = addVideoListeners(video) {
            val size = IntSize(video.videoWidth, video.videoHeight)
            if (size != frameSize && size.width > 0) frameSize = size
            wake.trySend(Unit)
        }
        onDispose { removeVideoListeners(video, listener) }
    }
    LaunchedEffect(target, video) {
        while (true) {
            // Playing: a copy per Compose frame. Paused: a few frames after each event (the decoder may
            // hand over the frame a moment after the event), then nothing until the next.
            if (video.paused) {
                repeat(SETTLE_FRAMES) { withFrameNanos { upload(target, video) } }
                wake.receive()
            } else {
                withFrameNanos { upload(target, video) }
            }
        }
    }
    Image(painter = target.painter, contentDescription = null, contentScale = contentScale, modifier = modifier)
}

@OptIn(ExperimentalComposeUiApi::class)
private fun upload(target: WebGLRenderTarget, video: HTMLVideoElement) {
    // A texture of another size (the video changed size, the target not resized yet) is skipped.
    if (target.size.width != video.videoWidth || target.size.height != video.videoHeight) {
        target.render { clearTexture(target.webGLContext) }
        return
    }
    target.render { uploadVideoFrame(target.webGLContext, target.webGlTexture, video) }
}

private fun IntSize.coerceAtLeastOne(): IntSize = IntSize(width.coerceAtLeast(1), height.coerceAtLeast(1))

private const val SETTLE_FRAMES = 3

/** Copies the frame [video] shows now into [texture], flipped to the framebuffer's bottom-up rows. */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun uploadVideoFrame(gl: WebGLRenderingContext, texture: WebGLTexture, video: HTMLVideoElement): Unit = js(
    """(function () {
        if (video.readyState < 2 || video.videoWidth === 0) return;
        gl.bindTexture(gl.TEXTURE_2D, texture);
        gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, true);
        gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, gl.RGBA, gl.UNSIGNED_BYTE, video);
        gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false);
        gl.bindTexture(gl.TEXTURE_2D, null);
    })()""",
)

/** Clears the bound framebuffer (the render target's texture) to transparent. */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun clearTexture(gl: WebGLRenderingContext): Unit = js(
    """(function () {
        gl.disable(gl.SCISSOR_TEST);
        gl.clearColor(0, 0, 0, 0);
        gl.clear(gl.COLOR_BUFFER_BIT);
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun addVideoListeners(video: HTMLVideoElement, onEvent: () -> Unit): JsAny = js(
    """(function () {
        var listener = function () { onEvent(); };
        ['loadeddata', 'seeked', 'resize', 'play', 'playing', 'canplay'].forEach(function (type) {
            video.addEventListener(type, listener);
        });
        return listener;
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun removeVideoListeners(video: HTMLVideoElement, listener: JsAny): Unit = js(
    """['loadeddata', 'seeked', 'resize', 'play', 'playing', 'canplay'].forEach(function (type) {
        video.removeEventListener(type, listener);
    })""",
)

internal actual fun displayLanguage(tag: String): String = languageName(tag)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun languageName(tag: String): String = js(
    """(function () {
        try { return new Intl.DisplayNames([navigator.language], { type: 'language' }).of(tag) || tag; }
        catch (e) { return tag; }
    })()""",
)
