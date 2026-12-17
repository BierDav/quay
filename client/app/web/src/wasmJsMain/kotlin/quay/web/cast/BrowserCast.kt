@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web.cast

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

// Chromecast from the browser, with Google's Cast Web Sender SDK. Chrome (and other Chromium browsers with
// Cast) load it from gstatic; elsewhere it is never loaded and the button never shows. The receiver is
// Google's Default Media Receiver, which fetches the stream itself: Quay's /stream URLs carry their token.

/** What to cast: the HLS stream from `WebAuth.startPlayback`, and where to start in it. */
data class CastMedia(
    val streamUrl: String,
    val title: String,
    val subtitle: String? = null,
    val imageUrl: String? = null,
    val startSeconds: Double = 0.0,
)

/** The Cast SDK's state, as `cast.framework.CastState`. */
enum class CastState {
    /** No SDK (not Chromium, no Cast) or no device on the network: no button. */
    UNAVAILABLE,
    NOT_CONNECTED,
    CONNECTING,
    CONNECTED,
}

@Stable
class BrowserCast internal constructor() {
    var state by mutableStateOf(CastState.UNAVAILABLE)
        internal set

    /** The receiver's name while connected. */
    var deviceName by mutableStateOf<String?>(null)
        internal set

    /** Where the receiver is in the video, in seconds, while connected (updated by the SDK about once a second). */
    var remotePosition by mutableDoubleStateOf(0.0)
        internal set

    var remoteDuration by mutableDoubleStateOf(0.0)
        internal set

    var remotePaused by mutableStateOf(true)
        internal set

    val isAvailable: Boolean get() = state != CastState.UNAVAILABLE

    val isConnected: Boolean get() = state == CastState.CONNECTED

    internal var media: () -> CastMedia? = { null }
    internal var onStarted: () -> Unit = {}
    internal var onEnded: (positionSeconds: Double) -> Unit = {}

    /** Whether this session's receiver has been given [media]; once per session. */
    private var loaded = false

    /**
     * Not connected: asks for a device (Chrome's picker), then plays [media] there. Connected: shows the
     * picker again, where the viewer can stop casting. Call it from a click.
     */
    fun requestSession() {
        if (!isAvailable) return
        castRequestSession()
    }

    fun togglePlay() = castTogglePlay()

    fun seekTo(seconds: Double) = castSeek(seconds)

    /** Ends the session and stops the receiver. */
    fun stop() = castStop()

    internal fun onState(name: String) {
        state = when (name) {
            "NOT_CONNECTED" -> CastState.NOT_CONNECTED
            "CONNECTING" -> CastState.CONNECTING
            "CONNECTED" -> CastState.CONNECTED
            else -> CastState.UNAVAILABLE
        }
    }

    internal fun onSessionStarted(device: String) {
        onDevice(device)
        load()
    }

    /** The receiver of a session that was running already (joined, or before this listener came): named, not loaded. */
    internal fun onDevice(device: String) {
        deviceName = device.ifEmpty { null }
    }

    /**
     * Plays [media] on the receiver of a session that was already running, started before this player opened (from
     * the Connect bar, say), unless the receiver already has it. Only a session picked in this tab: the SDK also joins
     * one another Quay tab started, whose video this must not replace. Call it once [media] is there.
     */
    fun join() {
        if (isConnected && pickedHere) load()
    }

    /** Whether the running session was picked in this tab, not one the SDK joined from another Quay tab. */
    var pickedHere by mutableStateOf(false)
        private set

    internal fun onPicked(here: Boolean) {
        pickedHere = here
    }

    private fun load() {
        if (loaded) return
        val next = media() ?: return
        loaded = true
        onStarted()
        castLoad(next.streamUrl, next.title, next.subtitle, next.imageUrl, next.startSeconds)
    }

    internal fun onSessionEnded() {
        deviceName = null
        val had = loaded
        loaded = false
        if (had) onEnded(remotePosition)
    }

    internal fun onProgress(position: Double, duration: Double, paused: Boolean) {
        remotePosition = position
        remoteDuration = duration
        remotePaused = paused
    }
}

/**
 * Remembers Cast for the player. Loads the SDK on first use (Chromium only). When a session starts, the
 * receiver plays [media] (null: nothing to cast, e.g. still loading) and [onStart] runs (pause the page's
 * own playback); when it ends, [onEnd] gets the receiver's last position (resume from it).
 */
@Composable
fun rememberBrowserCast(
    media: () -> CastMedia?,
    onStart: () -> Unit = {},
    onEnd: (positionSeconds: Double) -> Unit = {},
): BrowserCast {
    val cast = remember { BrowserCast() }
    val currentMedia by rememberUpdatedState(media)
    val start by rememberUpdatedState(onStart)
    val end by rememberUpdatedState(onEnd)
    cast.media = { currentMedia() }
    cast.onStarted = { start() }
    cast.onEnded = { end(it) }
    DisposableEffect(cast) {
        val handle = castAttach(
            onState = cast::onState,
            onSessionStarted = cast::onSessionStarted,
            onDevice = cast::onDevice,
            onPicked = cast::onPicked,
            onSessionEnded = cast::onSessionEnded,
            onProgress = cast::onProgress,
        )
        onDispose { castDetach(handle) }
    }
    return cast
}

/**
 * Loads the SDK once (Chromium only) and reports its state, sessions and the receiver's progress to the
 * callbacks until [castDetach]. Returns the handle [castDetach] takes.
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun castAttach(
    onState: (String) -> Unit,
    onSessionStarted: (String) -> Unit,
    onDevice: (String) -> Unit,
    onPicked: (Boolean) -> Unit,
    onSessionEnded: () -> Unit,
    onProgress: (Double, Double, Boolean) -> Unit,
): JsAny = js(
    """(function () {
        var quay = window.quayCast || (window.quayCast = { listeners: [], ready: false });
        var listener = { onState: onState, onSessionStarted: onSessionStarted, onDevice: onDevice,
            onPicked: onPicked, onSessionEnded: onSessionEnded, onProgress: onProgress };
        var deviceOf = function (session) {
            var device = session && session.getCastDevice();
            return device ? device.friendlyName || '' : '';
        };
        quay.listeners.push(listener);
        var each = function (call) { quay.listeners.slice().forEach(call); };
        var setUp = function () {
            if (quay.context) return;
            var framework = window.cast && window.cast.framework;
            if (!framework || !window.chrome || !chrome.cast) return;
            var context = framework.CastContext.getInstance();
            context.setOptions({
                receiverApplicationId: chrome.cast.media.DEFAULT_MEDIA_RECEIVER_APP_ID,
                autoJoinPolicy: chrome.cast.AutoJoinPolicy.ORIGIN_SCOPED,
            });
            quay.context = context;
            quay.player = new framework.RemotePlayer();
            quay.controller = new framework.RemotePlayerController(quay.player);
            var progress = function () {
                var p = quay.player;
                each(function (l) { l.onProgress(p.currentTime || 0, p.duration || 0, !!p.isPaused); });
            };
            ['CURRENT_TIME_CHANGED', 'DURATION_CHANGED', 'IS_PAUSED_CHANGED'].forEach(function (type) {
                quay.controller.addEventListener(framework.RemotePlayerEventType[type], progress);
            });
            context.addEventListener(framework.CastContextEventType.CAST_STATE_CHANGED, function (event) {
                quay.state = event.castState;
                each(function (l) { l.onState(event.castState); });
            });
            context.addEventListener(framework.CastContextEventType.SESSION_STATE_CHANGED, function (event) {
                var state = event.sessionState;
                if (state === framework.SessionState.SESSION_STARTED) {
                    each(function (l) { l.onSessionStarted(deviceOf(event.session)); });
                } else if (state === framework.SessionState.SESSION_RESUMED) {
                    each(function (l) { l.onDevice(deviceOf(event.session)); });
                } else if (state === framework.SessionState.SESSION_ENDED) {
                    quay.chosen = null;
                    each(function (l) { l.onPicked(false); });
                    each(function (l) { l.onSessionEnded(); });
                }
            });
            quay.state = context.getCastState();
            each(function (l) { l.onState(quay.state); });
        };
        quay.setUp = setUp;
        if (quay.context) {
            onState(quay.state || quay.context.getCastState());
            var current = quay.context.getCurrentSession();
            if (current) onDevice(deviceOf(current));
            onPicked(!!(current && quay.chosen && current.getSessionId() === quay.chosen));
        } else if (!quay.loading) {
            // Only Chromium browsers can cast; the SDK script needs window.chrome.
            var chromium = !!window.chrome && /Chrome|CriOS|Edg\//.test(navigator.userAgent) &&
                !/iPhone|iPad|iPod/.test(navigator.userAgent);
            if (chromium) {
                quay.loading = true;
                window.__onGCastApiAvailable = function (available) { if (available) quay.setUp(); };
                var script = document.createElement('script');
                script.src = 'https://www.gstatic.com/cv/js/sender/v1/cast_sender.js?loadCastFramework=1';
                script.async = true;
                document.head.appendChild(script);
            }
        }
        return listener;
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun castDetach(handle: JsAny): Unit = js(
    """(function () {
        var quay = window.quayCast;
        if (!quay) return;
        quay.listeners = quay.listeners.filter(function (l) { return l !== handle; });
    })()""",
)

private fun castRequestSession(): Unit = js(
    """(function () {
        var quay = window.quayCast;
        if (!quay || !quay.context) return;
        // Remembers the session picked here, which this tab's players may take over (pickedHere). Rejects when
        // the viewer closes the picker; that is not an error worth reporting.
        quay.context.requestSession().then(function () {
            var session = quay.context.getCurrentSession();
            quay.chosen = session ? session.getSessionId() : null;
            quay.listeners.forEach(function (l) { l.onPicked(!!quay.chosen); });
        }).catch(function () {});
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun castLoad(url: String, title: String, subtitle: String?, imageUrl: String?, startSeconds: Double): Unit = js(
    """(function () {
        var quay = window.quayCast;
        var session = quay && quay.context && quay.context.getCurrentSession();
        if (!session) return;
        var media = chrome.cast.media;
        // Quay packages HLS as fMP4; receivers assume MPEG-TS segments unless told.
        var info = new media.MediaInfo(url, 'application/x-mpegurl');
        info.streamType = media.StreamType.BUFFERED;
        info.hlsSegmentFormat = media.HlsSegmentFormat.FMP4;
        info.hlsVideoSegmentFormat = media.HlsVideoSegmentFormat.FMP4;
        var metadata = new media.GenericMediaMetadata();
        metadata.title = title;
        if (subtitle) metadata.subtitle = subtitle;
        if (imageUrl) metadata.images = [new chrome.cast.Image(imageUrl)];
        info.metadata = metadata;
        var request = new media.LoadRequest(info);
        request.autoplay = true;
        request.currentTime = startSeconds > 0 ? startSeconds : 0;
        session.loadMedia(request).catch(function (error) { console.warn('Cast load failed', error); });
    })()""",
)

private fun castTogglePlay(): Unit = js(
    "(function () { var q = window.quayCast; if (q && q.controller) q.controller.playOrPause(); })()",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun castSeek(seconds: Double): Unit = js(
    """(function () {
        var q = window.quayCast;
        if (!q || !q.controller) return;
        q.player.currentTime = seconds;
        q.controller.seek();
    })()""",
)

private fun castStop(): Unit = js(
    """(function () {
        var q = window.quayCast;
        if (q && q.context && q.context.getCurrentSession()) q.context.endCurrentSession(true);
    })()""",
)
