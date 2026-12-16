@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import quay.ui.shared.tv.RemoteMediaKey
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import quay.ui.shared.tv.webOrigin
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

/**
 * How wide a TV screen is in dp, whatever its pixels: the 10-foot scale of Android TV (960 x 540 dp), so a 1080p
 * Samsung TV draws everything twice as large as a desktop browser would.
 */
private const val TV_WIDTH_DP = 960f

/** The TV's safe area: content keeps this far from the screen's edges, which some TVs still crop. */
internal val TvWindowInsets = WindowInsets(left = 24.dp, top = 16.dp, right = 24.dp, bottom = 16.dp)

/**
 * The browser app as a TV app, on a Samsung TV (Tizen; [isTvBrowser]) or with `?tv=1` in any browser to try it
 * with the keyboard's arrows, Enter and Escape; `?tv=0` turns it off again. Null in a normal browser.
 */
internal fun createTvRemote(): TvRemote? {
    if (!isTvBrowser()) return null
    val remote = TvRemote()
    listenToRemote(
        onBack = remote::back,
        onMedia = { name -> RemoteMediaKey.entries.firstOrNull { it.name == name }?.let(remote::press) },
    )
    keepKeyboardFocus()
    return remote
}

/**
 * [content] as the TV shows it: [TvRemoteScope] for the remote, drawn at the 10-foot scale. Back at the app's root
 * leaves the TV app ([exitTvApp]), and links open as [openLink] opens them.
 */
@Composable
internal fun TvHost(remote: TvRemote, content: @Composable () -> Unit) {
    val width = LocalWindowInfo.current.containerSize.width
    val fontScale = LocalDensity.current.fontScale
    val density = remember(width, fontScale) { Density(width.coerceAtLeast(1) / TV_WIDTH_DP, fontScale) }
    CompositionLocalProvider(LocalDensity provides density, LocalUriHandler provides TvUriHandler) {
        TvRemoteScope(remote, onExit = ::exitTvApp) { content() }
    }
}

/**
 * Under the full-window player on a TV, the app is laid out but not placed: the remote's focus can't wander onto it
 * behind the video, and the TV doesn't draw what nobody sees.
 */
internal fun Modifier.hiddenUnderPlayer(hidden: Boolean): Modifier = if (!hidden) {
    this
} else {
    layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {}
    }
}

/**
 * What opens a URL, such as the TV's own pairing page, in a browser apart from the app, so the app keeps running (and
 * keeps polling) behind it: the TV's own browser where the Quay TV app's launcher hosts this page
 * ([canOpenInTvBrowser]); null anywhere else, `?tv=1` in a desktop browser included, which hides "Sign in on this TV".
 * Opening the pairing page in the app's own tab would stop the TV waiting for the approval it gives.
 */
internal fun tvExternalOpener(): ((String) -> Unit)? =
    if (canOpenInTvBrowser()) ({ url -> openInTvBrowser(url) }) else null

/**
 * [tvExternalOpener], again once the launcher's bridge arrives: the launcher says hello when the frame has loaded,
 * which can be after the app's first frame, and `tv.js` then dispatches `quay-tv-bridge-ready`.
 */
@Composable
internal fun rememberTvExternalOpener(): ((String) -> Unit)? {
    var opener by remember { mutableStateOf(tvExternalOpener()) }
    DisposableEffect(Unit) {
        val listener = onTvBridgeReady { opener = tvExternalOpener() }
        opener = tvExternalOpener() // in case it arrived before the listener
        onDispose { stopTvBridgeReady(listener) }
    }
    return opener
}

@Suppress("UnusedParameter") // read by the JavaScript body
private fun onTvBridgeReady(onReady: () -> Unit): JsAny = js(
    """(() => {
        const listener = () => onReady();
        window.addEventListener('quay-tv-bridge-ready', listener);
        return listener;
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun stopTvBridgeReady(listener: JsAny): Unit =
    js("window.removeEventListener('quay-tv-bridge-ready', listener)")

/**
 * Whether the identity provider's page may open inside the app on this TV. Not on a Samsung TV: the app's own view
 * is driven by the remote's D-pad only, and the provider's page can't be used there, so it signs in from a phone or
 * in the TV's own browser instead. In a desktop browser trying `?tv=1` it may.
 */
internal fun tvInAppSignIn(): Boolean = !isTizenApp()

/** What this TV is called on the phone that signs it in. */
internal fun tvDeviceName(): String = if (isTizenApp()) "Samsung TV" else "TV browser"

/**
 * Whether this is a TV: the Quay TV app's launcher opens the web app with `?tv=tizen`, and `?tv=1` tries TV mode in
 * any browser; the choice is kept for the tab (`?tv=0` turns it off again; other values are ignored). Packaged Tizen
 * pages, which have `window.tizen`, are TV mode too. A Samsung TV's own browser also says Tizen in its user agent but
 * has a pointer, and shows the normal web app (the pairing sign-in's page, say). `?tv=tizen` also notes where in the
 * tab's history the launcher is (see [exitTvApp]); the parameter is dropped from the address once read, keeping the
 * rest of it and its fragment.
 */
private fun isTvBrowser(): Boolean = tvFlag().let { it == "1" || it == "tizen" } || hasTizenApi()

private fun hasTizenApi(): Boolean = js("typeof window.tizen !== 'undefined'")

/**
 * Whether the Quay TV app for Samsung TVs shows this page (it opened it with `?tv=tizen`), with or without the bridge
 * of a current launcher. Its web view shows nothing but Quay, so the sign-in doesn't open the identity provider there.
 */
internal fun isTizenApp(): Boolean = tvFlag() == "tizen"

/** The tab's `?tv=` choice, read from the address once and kept in session storage; null when there is none. */
private fun tvFlag(): String? = js(
    """(() => {
        const params = new URLSearchParams(window.location.search);
        const raw = params.get('tv');
        const flag = raw === '0' || raw === '1' || raw === 'tizen' ? raw : null;
        let stored = null;
        try {
            if (flag !== null) window.sessionStorage.setItem('quay.tv', flag);
            if (flag === 'tizen' && window.sessionStorage.getItem('quay.tv.launcher') === null) {
                window.sessionStorage.setItem('quay.tv.launcher', String(window.history.length - 2));
            }
            stored = window.sessionStorage.getItem('quay.tv');
        } catch (e) {}
        if (flag !== null) {
            params.delete('tv');
            const query = params.toString();
            const address = window.location.pathname + (query ? '?' + query : '') + window.location.hash;
            window.history.replaceState(null, '', address);
        }
        return flag !== null ? flag : stored;
    })()""",
)

/**
 * Listens for the keys a Samsung remote sends that Compose doesn't know: Back (key code 10009) and the media keys,
 * which the launcher registered with `tizen.tvinputdevice`. Escape counts as Back, so a desktop browser tries the
 * TV's Back with the keyboard. They are caught before Compose sees them, on the window, while capturing.
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun listenToRemote(onBack: () -> Unit, onMedia: (String) -> Unit): Unit = js(
    """{
        const media = {
            415: 'PLAY', 19: 'PAUSE', 10252: 'PLAY_PAUSE', 413: 'STOP', 412: 'REWIND', 417: 'FAST_FORWARD',
            179: 'PLAY_PAUSE', 178: 'STOP', 227: 'REWIND', 228: 'FAST_FORWARD'
        };
        const named = {
            MediaPlayPause: 'PLAY_PAUSE', MediaPlay: 'PLAY', MediaPause: 'PAUSE', MediaStop: 'STOP',
            MediaRewind: 'REWIND', MediaFastForward: 'FAST_FORWARD'
        };
        const swallow = (event) => {
            event.preventDefault();
            event.stopImmediatePropagation();
        };
        window.addEventListener('keydown', (event) => {
            if (event.keyCode === 10009 || event.key === 'XF86Back' || event.key === 'GoBack' || event.key === 'Escape') {
                swallow(event);
                onBack();
                return;
            }
            const key = media[event.keyCode] || named[event.key];
            if (key) {
                swallow(event);
                onMedia(key);
            }
        }, true);
        window.addEventListener('keyup', (event) => {
            if (event.keyCode === 10009 || event.key === 'XF86Back' || event.key === 'GoBack' || event.key === 'Escape') {
                swallow(event);
            }
        }, true);
    }""",
)

/**
 * Keeps the keyboard on Compose's canvas: a TV has no pointer to click into the page first, and the remote's keys go
 * wherever the page's focus is. The canvas sits in a shadow root a few levels under `<compose-component>`, and takes
 * keys itself. A text field's input element, in that shadow root or not, keeps its focus.
 */
private fun keepKeyboardFocus(): Unit = js(
    """{
        let canvas = null;
        const findCanvas = () => {
            if (canvas && canvas.isConnected) return canvas;
            canvas = null;
            for (const element of document.querySelectorAll('compose-component *, body > *')) {
                const found = element.shadowRoot && element.shadowRoot.querySelector('canvas');
                if (found) { canvas = found; break; }
            }
            return canvas;
        };
        const focusCompose = () => {
            const target = findCanvas();
            if (!target) return false;
            const root = target.getRootNode();
            const inside = root !== document && root.activeElement;
            const typing = /^(INPUT|TEXTAREA)$/.test((document.activeElement || {}).tagName || '');
            if (!inside && !typing) target.focus({ preventScroll: true });
            return true;
        };
        const timer = window.setInterval(() => {
            if (focusCompose()) window.clearInterval(timer);
        }, 200);
        window.addEventListener('keydown', focusCompose, true);
        window.addEventListener('focus', focusCompose);
    }""",
)

/**
 * Opens [url] where the app opens links. In the Quay TV app for Samsung TVs ([isTizenApp]) that is the TV's own
 * browser ([openInTvBrowser]), for every web address, the app's own server's included: the TV app's web view shows
 * nothing but the Quay app, which the remote drives, and other pages need the browser's pointer. A TV app whose
 * launcher predates the bridge opens nothing. Anywhere else, `?tv=1` in a desktop browser included, a new tab.
 */
internal fun openLink(url: String) {
    if (isTizenApp()) openInTvBrowser(url) else openInNewTab(url)
}

private object TvUriHandler : UriHandler {
    override fun openUri(uri: String) = openLink(uri)
}

/**
 * Whether the Quay TV app hosts this page: on a Samsung TV its launcher shows the web app in a frame and answered the
 * page's hello (`tv.js`), which it does as soon as the page has loaded, before the app starts.
 */
internal fun hasTvBridge(): Boolean = js("typeof window.quayTvBridge === 'function'")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun tvBridge(action: String, url: String?): Unit = js("window.quayTvBridge(action, url)")

/**
 * Whether [openInTvBrowser] can open a page in the TV's own browser: the Quay TV app's launcher hosts this page
 * ([hasTvBridge]). It answers the page's hello once the page has loaded, before the app has started, so this holds
 * from the app's first frame on. For the TV's sign-in by pairing, which offers "Sign in on this TV" only then.
 */
fun canOpenInTvBrowser(): Boolean = hasTvBridge()

/**
 * Opens [url], an http or https address, in the TV's own browser, outside the app, when the Quay TV app hosts this
 * page ([canOpenInTvBrowser]); false, opening nothing, anywhere else. The browser comes to the front; Quay stays open
 * behind it, where the remote's Back or the TV's app bar returns to it.
 *
 * The TV app's own web view shows nothing but Quay: it has no pointer, so other sites can't be used there. Pages of
 * the app's own server that are made for a pointer, like the pairing sign-in's verification page (where someone signs
 * in and approves the TV), open in the TV's browser with this too.
 */
fun openInTvBrowser(url: String): Boolean {
    if (!hasTvBridge() || webOrigin(url) == null) return false
    tvBridge("open", url)
    return true
}

/**
 * Leaves the TV app: through the TV app's launcher where it hosts this page ([hasTvBridge]), through Tizen's
 * application API where the page may use it, otherwise back through the tab's history to the launcher page of a TV
 * app from before the bridge, which closes the app when it shows again. In a desktop browser trying `?tv=1` there is
 * nothing to leave.
 */
internal fun exitTvApp() {
    if (hasTvBridge()) tvBridge("exit", null) else exitWithoutBridge()
}

private fun exitWithoutBridge(): Unit = js(
    """{
        let done = false;
        try {
            if (window.tizen && window.tizen.application) {
                window.tizen.application.getCurrentApplication().exit();
                done = true;
            }
        } catch (e) {}
        if (!done) {
            let launcher = null;
            try { launcher = window.sessionStorage.getItem('quay.tv.launcher'); } catch (e) {}
            const steps = launcher === null ? 0 : Number(launcher) - (window.history.length - 1);
            if (steps < 0) window.history.go(steps);
        }
    }""",
)
