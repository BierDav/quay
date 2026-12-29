@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web.cast

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import quay.ui.i18n.quayString
import quay.ui.player.PlayerIconButton
import quay.ui.player.PlayerIconInk
import quay.ui.resources.Res
import quay.ui.resources.player_exit_pip
import quay.ui.resources.player_pip
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

/**
 * The browser's picture in picture for the player's `<video>` (`PlayerSession.videoElement()`): the standard
 * `requestPictureInPicture()`, or Safari's presentation mode. Nucleus keeps that element out of the page;
 * Safari only floats an element in the page, so it is parked there, invisible, while it floats.
 */
@Stable
class BrowserPictureInPicture internal constructor(private val video: JsAny?) {
    /** Whether this browser can float the video (Chromium, Safari; not Firefox, which has its own toggle). */
    val isSupported: Boolean = video != null && pipSupported(video)

    /** Whether the video floats in its window; the page keeps drawing it too. */
    var isActive by mutableStateOf(false)
        private set

    /** Floats the video. Call it from a click: browsers only allow it in response to one. */
    fun enter() {
        if (isSupported && !isActive) video?.let(::pipEnter)
    }

    fun exit() {
        if (isActive) pipExit()
    }

    fun toggle() = if (isActive) exit() else enter()

    internal fun watch(): JsAny? = video?.let { element -> pipWatch(element) { active -> isActive = active } }

    internal fun unwatch(handle: JsAny?) {
        if (video != null && handle != null) pipUnwatch(video, handle)
    }
}

/** Remembers picture in picture for [video] (`PlayerSession.videoElement()`), leaving it when disposed. */
@Composable
fun rememberBrowserPictureInPicture(video: JsAny?): BrowserPictureInPicture {
    val pip = remember(video) { BrowserPictureInPicture(video) }
    DisposableEffect(pip) {
        val handle = pip.watch()
        onDispose {
            pip.exit()
            pip.unwatch(handle)
        }
    }
    return pip
}

/**
 * The player's picture in picture button (a [PlayerIconButton]); nothing where the browser cannot float
 * video. [icon] draws the icon, given whether the video floats. Meant for `PlayerScreen`'s `actions` slot.
 */
@Composable
fun PictureInPictureButton(
    pip: BrowserPictureInPicture,
    modifier: Modifier = Modifier,
    icon: @Composable (active: Boolean) -> Unit = {
        Icon(Icons.Rounded.PictureInPictureAlt, contentDescription = null, tint = PlayerIconInk)
    },
) {
    if (!pip.isSupported) return
    val label = quayString(if (pip.isActive) Res.string.player_exit_pip else Res.string.player_pip)
    PlayerIconButton(label, pip::toggle, modifier) { icon(pip.isActive) }
}

@Suppress("UnusedParameter") // read by the JavaScript body
private fun pipSupported(video: JsAny): Boolean = js(
    """(function () {
        if (video.disablePictureInPicture) return false;
        if (document.pictureInPictureEnabled && typeof video.requestPictureInPicture === 'function') return true;
        return typeof video.webkitSupportsPresentationMode === 'function' &&
            video.webkitSupportsPresentationMode('picture-in-picture');
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun pipEnter(video: JsAny): Unit = js(
    """(function () {
        // Safari floats only elements in the page: park the detached element there, invisible.
        if (!video.isConnected) {
            video.dataset.quayParked = 'true';
            video.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;opacity:0;pointer-events:none';
            document.body.appendChild(video);
        }
        if (document.pictureInPictureEnabled && typeof video.requestPictureInPicture === 'function') {
            video.requestPictureInPicture().catch(function (error) {
                console.warn('Picture in picture failed', error);
            });
        } else if (typeof video.webkitSetPresentationMode === 'function') {
            video.webkitSetPresentationMode('picture-in-picture');
        }
    })()""",
)

private fun pipExit(): Unit = js(
    """(function () {
        if (document.pictureInPictureElement) {
            document.exitPictureInPicture().catch(function () {});
            return;
        }
        var floating = document.querySelector('video[data-quay-parked]');
        if (floating && floating.webkitPresentationMode === 'picture-in-picture') {
            floating.webkitSetPresentationMode('inline');
        }
    })()""",
)

/** Reports entering and leaving picture in picture to [onChange]; returns the handle [pipUnwatch] takes. */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun pipWatch(video: JsAny, onChange: (Boolean) -> Unit): JsAny = js(
    """(function () {
        var unpark = function () {
            if (video.dataset.quayParked) {
                delete video.dataset.quayParked;
                video.style.cssText = '';
                video.remove();
            }
        };
        var handle = {
            enter: function () { onChange(true); },
            leave: function () { onChange(false); unpark(); },
            mode: function () {
                var floating = video.webkitPresentationMode === 'picture-in-picture';
                onChange(floating);
                if (!floating) unpark();
            },
        };
        video.addEventListener('enterpictureinpicture', handle.enter);
        video.addEventListener('leavepictureinpicture', handle.leave);
        video.addEventListener('webkitpresentationmodechanged', handle.mode);
        return handle;
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun pipUnwatch(video: JsAny, handle: JsAny): Unit = js(
    """(function () {
        video.removeEventListener('enterpictureinpicture', handle.enter);
        video.removeEventListener('leavepictureinpicture', handle.leave);
        video.removeEventListener('webkitpresentationmodechanged', handle.mode);
        if (!video.dataset.quayParked) return;
        // Still floating (leaving it is asynchronous): take the element out of the page once it is back.
        var unpark = function () {
            if (document.pictureInPictureElement === video) return;
            if (video.webkitPresentationMode === 'picture-in-picture') return;
            video.removeEventListener('leavepictureinpicture', unpark);
            video.removeEventListener('webkitpresentationmodechanged', unpark);
            delete video.dataset.quayParked;
            video.style.cssText = '';
            video.remove();
        };
        video.addEventListener('leavepictureinpicture', unpark);
        video.addEventListener('webkitpresentationmodechanged', unpark);
        unpark();
    })()""",
)
