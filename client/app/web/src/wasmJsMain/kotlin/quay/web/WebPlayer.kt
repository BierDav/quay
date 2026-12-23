@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import quay.data.download.SURROUND_BANDWIDTH
import quay.data.download.masterAddress
import quay.data.sync.ProfileSyncStore
import quay.player.UnsupportedVideoException
import quay.ui.player.ConnectPlayerEffect
import quay.ui.player.ConnectPlayerReceiver
import quay.ui.player.FullscreenTransition
import quay.ui.player.KeepPlayerState
import quay.ui.player.PlayerBackend
import quay.ui.player.PlayerIconButton
import quay.ui.player.PlayerScreen
import quay.ui.player.PlayerStream
import quay.ui.player.PlayerWindow
import quay.ui.player.PointerActivity
import quay.ui.shared.connect.ApiConnectServer
import quay.ui.shared.connect.ConnectHost
import quay.ui.shared.connect.QuayConnect
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.tv.LocalTvMode
import quay.web.cast.WebCastTargets
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsModule
import kotlin.js.js
import quay.api.generated.models.IntroInterval as IntroRequest

/** Whether this browser and its connection do for surround sound (`surround.mjs` in the resources). */
@JsModule("./surround.mjs")
private external object Surround {
    fun sound(bandwidth: Double): String
    fun follow()
}

/** Whether this browser has a decoder for HEVC, which on Windows and Linux takes a graphics chip that does it. */
private fun playsHevc(): Boolean = js(
    """(() => {
        const type = 'video/mp4; codecs="hvc1.1.6.L120.90"';
        const source = globalThis.ManagedMediaSource ?? globalThis.MediaSource;
        if (source?.isTypeSupported) return source.isTypeSupported(type);
        return document.createElement('video').canPlayType(type) !== '';
    })()""",
)

/** Streams for the browser player: hls.js over MSE, or the browser's own HLS player without MSE. */
internal class WebPlayerBackend(
    private val auth: WebAuth,
    private val profile: String,
    private val store: ProfileSyncStore,
) : PlayerBackend {
    init {
        Surround.follow()
    }

    override suspend fun open(videoId: String): PlayerStream {
        // Without this, a browser that lacks the decoder shows a black picture or an error nobody understands.
        val video = store.session.database.titlesQueries.selectVideoById(videoId).awaitAsOneOrNull()?.video
        if (video?.codec == "hevc" && !playsHevc()) throw UnsupportedVideoException()
        val playback = auth.startPlayback(videoId, profile)
        // A package the server still makes grows until it ends; the player shows the whole video's duration.
        val live = if (playback.live == true) playback.durationSeconds ?: 0.0 else null
        val sound = Surround.sound(SURROUND_BANDWIDTH.toDouble())
        return PlayerStream(
            masterAddress(playback.streamUrl, sound),
            playback.positionSeconds,
            // A Cast device says nothing of what it can play.
            shareUrl = playback.streamUrl,
            liveDurationSeconds = live,
        )
    }

    override suspend fun setIntro(videoId: String, interval: IntroRequest?) = auth.withSignedInApi(profile) { client ->
        val response = if (interval == null) {
            client.videos.deleteVideoIntro(videoId)
        } else {
            client.videos.putVideoIntro(videoId, interval)
        }
        if (!response.success) throw WebApiException("Could not save the intro marker.")
    }
}

/**
 * The page as the player's window: fullscreen through the browser's Fullscreen API, the pointer from
 * the page's root (fed by [pointerMoved] and [pointerLeft]), no traffic lights and nothing to drag.
 */
internal class WebPlayerWindow : PlayerWindow {
    private val activity = MutableSharedFlow<PointerActivity>(extraBufferCapacity = 4)

    override val pointer: Flow<PointerActivity> = activity

    override val isFullscreen: Boolean get() = isPageFullscreen()

    override val canFullscreen: Boolean = isFullscreenEnabled()

    // The browser reports only that fullscreen changed; FullscreenState marks a transition's start itself
    // when the player asks for it.
    override val fullscreenTransitions: Flow<FullscreenTransition> = callbackFlow {
        val listener = addFullscreenListener { trySend(FullscreenTransition(isPageFullscreen(), finished = true)) }
        awaitClose { removeFullscreenListener(listener) }
    }

    override fun setFullscreen(fullscreen: Boolean) {
        if (fullscreen) requestPageFullscreen() else exitPageFullscreen()
    }

    override fun hideCursorUntilMouseMoves() = hideCursor()

    fun pointerMoved() {
        activity.tryEmit(PointerActivity.MOVED)
    }

    fun pointerLeft() {
        activity.tryEmit(PointerActivity.LEFT)
    }
}

/**
 * Shows the full-window player over the app while the bridge has something to play, and keeps what it plays in
 * [uiState] so a reload reopens it.
 */
@Composable
internal fun NowPlaying(
    platform: WebPlatformBridge,
    store: ProfileSyncStore,
    auth: WebAuth,
    hostScope: CoroutineScope,
    window: WebPlayerWindow,
    connect: WebConnect,
    uiState: UiStateKeeper? = null,
) {
    val request by platform.nowPlaying.collectAsStateWithLifecycle()
    val backend = remember(auth, platform.profile, store) { WebPlayerBackend(auth, platform.profile, store) }
    val browserBack = remember(platform) { BrowserPlayerBack() }
    // Keep the history entry when a different title takes over the full-window player.
    if (request != null && !LocalTvMode.current && platform.playerDock.full) {
        PlayerBrowserBack { browserBack.leave() }
    }
    request?.let { current ->
        // One player per show: the next episode takes over the window as it stands (full screen, say), while
        // the player itself starts a new session for it.
        key(current.titleId, current.trailer) {
            PlayerScreen(
                request = current,
                processing = connect.connect.processing,
                store = store,
                backend = backend,
                hostScope = hostScope,
                window = window,
                close = platform::closePlayer,
                playNext = platform::play,
                extras = { session ->
                    KeepPlayerState(uiState, current, session)
                    val extras = rememberWebPlayerExtras(session, connect, platform.playerDock)
                    SideEffect {
                        browserBack.leave = {
                            if (!extras.dockOnBack()) platform.closePlayer()
                        }
                    }
                    // While casting, the paused page player is not what plays: Connect leaves it alone.
                    ConnectPlayerEffect(
                        connect.connect,
                        connect.receiver,
                        current,
                        session,
                        platform::closePlayer,
                        away = { extras.casting },
                    )
                    extras
                },
            )
            if (platform.playerDock.docked) {
                Box(
                    Modifier.fillMaxSize().clickable(
                        onClickLabel = "Return to player",
                        onClick = platform.playerDock::expand,
                    ),
                ) {
                    Box(Modifier.align(Alignment.TopEnd)) {
                        PlayerIconButton(Icons.Rounded.Close, "Close player", platform::closePlayer)
                    }
                }
            }
        }
    }
}

private class BrowserPlayerBack {
    var leave: () -> Unit = {}
}

/** Makes browser Back leave the full-window player before it leaves the app. */
@Composable
private fun PlayerBrowserBack(onBack: () -> Unit) {
    val back by rememberUpdatedState(onBack)
    DisposableEffect(Unit) {
        val listener = installPlayerHistory(active = true) { back() }
        onDispose { removePlayerHistory(listener) }
    }
}

/** Watches for player entries that survive a reload while the app is browsing. */
internal fun initializePlayerHistory() {
    installPlayerHistory(active = false) {}
}

@Suppress("UnusedParameter") // read by the JavaScript body
private fun installPlayerHistory(active: Boolean, onBack: () -> Unit): JsAny = js(
    """(() => {
        const key = 'quayFullWindowPlayer';
        // History cannot delete an entry. Keep handling it while the app browses
        // so Forward cannot leave a closed player's entry selected.
        const history = window.quayPlayerHistory ??= (() => {
            let leave = null;
            let returning = false;
            const atPlayer = () => window.history.state?.[key] === true;
            const push = () => window.history.pushState({ ...window.history.state, [key]: true }, '');
            const returnToBrowse = () => {
                if (!atPlayer() || returning) return;
                returning = true;
                window.history.back();
            };
            window.addEventListener('popstate', () => {
                if (returning) {
                    returning = false;
                    if (leave && !atPlayer()) push();
                } else if (atPlayer()) {
                    if (!leave) returnToBrowse();
                } else {
                    leave?.();
                }
            });
            return (onLeave) => {
                if (!onLeave) {
                    if (!leave) returnToBrowse();
                    return () => {};
                }
                leave = onLeave;
                if (!atPlayer() && !returning) push();
                return () => {
                    if (leave !== onLeave) return;
                    leave = null;
                    returnToBrowse();
                };
            };
        })();
        return history(active ? onBack : null);
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun removePlayerHistory(dispose: JsAny): Unit = js("dispose()")

/** The tab's Quay Connect: online while signed in, its commands carried out by the shared player. */
internal class WebConnect(val connect: QuayConnect, val receiver: ConnectPlayerReceiver) {
    val host = ConnectHost(connect)

    /** Google Cast, for the Connect bar and the player's Connect card alike. */
    val cast = WebCastTargets()
}

@Composable
internal fun rememberWebConnect(platform: WebPlatformBridge, scope: CoroutineScope, tv: Boolean): WebConnect {
    val connect = remember(platform, tv) {
        val receiver = ConnectPlayerReceiver(open = platform::play)
        val quayConnect = QuayConnect(
            webConnectIdentity(tv),
            ApiConnectServer(platform),
            scope,
            // A TV is the screen in front of whoever presses Play on its remote.
            alwaysPlayHere = tv,
            store = WebWatchOn(platform.profile),
        )
        WebConnect(quayConnect, receiver).also {
            it.connect.receiver = receiver
        }
    }
    DisposableEffect(connect) {
        connect.connect.start()
        onDispose { connect.connect.stop() }
    }
    return connect
}

private fun isPageFullscreen(): Boolean = js("document.fullscreenElement != null")

private fun isFullscreenEnabled(): Boolean = js("document.fullscreenEnabled === true")

private fun requestPageFullscreen(): Unit = js("document.documentElement.requestFullscreen().catch(function () {})")

private fun exitPageFullscreen(): Unit =
    js("{ if (document.fullscreenElement != null) document.exitFullscreen().catch(function () {}); }")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun addFullscreenListener(onChange: () -> Unit): JsAny = js(
    """(function () {
        var listener = function () { onChange(); };
        document.addEventListener('fullscreenchange', listener);
        return listener;
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun removeFullscreenListener(listener: JsAny): Unit =
    js("document.removeEventListener('fullscreenchange', listener)")

/**
 * Hides the pointer over the page until the mouse moves. Compose sets the canvas's own cursor, so a
 * page-wide `!important` rule overrides it, the shadow root Compose draws in included.
 */
private fun hideCursor(): Unit = js(
    """{
        if (document.getElementById('quay-hide-cursor')) return;
        var css = '* { cursor: none !important; }';
        var style = document.createElement('style');
        style.id = 'quay-hide-cursor';
        style.textContent = css;
        document.head.appendChild(style);
        var shadows = [];
        document.querySelectorAll('*').forEach(function (element) {
            if (element.shadowRoot) {
                var inner = document.createElement('style');
                inner.textContent = css;
                element.shadowRoot.appendChild(inner);
                shadows.push(inner);
            }
        });
        var show = function () {
            style.remove();
            shadows.forEach(function (inner) { inner.remove(); });
            document.removeEventListener('mousemove', show, true);
        };
        document.addEventListener('mousemove', show, true);
    }""",
)
