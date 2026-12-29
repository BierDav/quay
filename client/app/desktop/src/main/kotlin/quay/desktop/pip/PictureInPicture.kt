package quay.desktop.pip

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import quay.desktop.MacNative

/** Where the player's video is in picture in picture. */
internal enum class PipPhase {
    /** In the window, drawn by Compose. */
    INACTIVE,

    /** In the floating panel (or on its way there); the window shows only a placeholder. */
    ACTIVE,

    /** Flying back into the window; Compose draws the video again once this ends. */
    RETURNING,
}

/**
 * macOS picture in picture for one player, the way IINA does it: the video lifts out of the window into the
 * system's floating panel and flies back into the window when the panel closes.
 *
 * While [isActive], an AVPlayerLayer on the window shows the video, so the player should not draw its own
 * (show a placeholder such as "Playing in Picture in Picture" instead), and should keep its HUD out of the way.
 */
@Stable
internal class MacPictureInPicture(private val player: VideoPlayerState, private val nsWindow: () -> Long?) {
    var phase by mutableStateOf(PipPhase.INACTIVE)
        private set

    /** True from entering until the video is back in the window: don't draw the video meanwhile. */
    val isActive: Boolean get() = phase != PipPhase.INACTIVE

    /** Asked for before the player had a video to show: it goes to the panel as soon as there is one. */
    internal var awaitsVideo by mutableStateOf(false)
        private set

    /** Whether this Mac offers picture in picture (PIP.framework present and the helpers loaded). */
    val isSupported: Boolean = MacNative.loaded && runCatching { MacPip.pipSupported() }.getOrDefault(false)

    /** Whether frames advance, for the panel's button and clock; a stall for media counts as paused. */
    internal var playing: () -> Boolean = { player.isPlaying && !player.isLoading }
    internal var onPlay: () -> Unit = { player.play() }
    internal var onPause: () -> Unit = { player.pause() }
    internal var onStop: () -> Unit = { player.pause() }
    internal var onSkip: (seconds: Double) -> Unit = {}

    /**
     * Moves the video into the panel. [videoRect] is where the player draws the video, from the window's top
     * left; null means the whole window. Returns false when picture in picture is unavailable, already on,
     * or the player has nothing open.
     */
    fun enter(videoRect: DpRect? = null): Boolean {
        if (!isSupported || isActive) return false
        val window = nsWindow() ?: return false
        val session = player.nativeSessionId() ?: return false
        val rect = videoRect ?: EmptyRect
        val entered = MacPip.enter(
            window,
            session,
            rect.left.value.toDouble(),
            rect.top.value.toDouble(),
            (rect.right - rect.left).value.toDouble(),
            (rect.bottom - rect.top).value.toDouble(),
            playing(),
            ::onEvent,
        )
        if (entered) {
            phase = PipPhase.ACTIVE
            awaitsVideo = false
        }
        return entered
    }

    /** Flies the video back into the window. */
    fun exit() {
        if (phase == PipPhase.ACTIVE) MacPip.exit()
    }

    fun toggle() {
        when {
            isActive -> exit()
            awaitsVideo -> awaitsVideo = false
            !enter(videoRect) -> awaitsVideo = true
        }
    }

    /** Where the video returns to; keep it current (e.g. from `onGloballyPositioned`) when it is not the window. */
    var videoRect: DpRect? = null
        set(value) {
            field = value
            if (isActive) {
                val rect = value ?: EmptyRect
                MacPip.setVideoRect(
                    rect.left.value.toDouble(),
                    rect.top.value.toDouble(),
                    (rect.right - rect.left).value.toDouble(),
                    (rect.bottom - rect.top).value.toDouble(),
                )
            }
        }

    private fun onEvent(event: Int, value: Double) {
        when (event) {
            MacPip.EVENT_PLAY -> onPlay()
            MacPip.EVENT_PAUSE -> onPause()
            MacPip.EVENT_STOP -> onStop()
            MacPip.EVENT_SKIP -> onSkip(value)
            MacPip.EVENT_WILL_CLOSE -> phase = PipPhase.RETURNING
            MacPip.EVENT_DID_CLOSE -> phase = PipPhase.INACTIVE
        }
    }

    internal fun publish(playing: Boolean) {
        if (phase != PipPhase.ACTIVE) return
        val playback = player.playback
        MacPip.setPlayback(
            playing,
            playback.positionMs.coerceAtLeast(0) / MILLIS,
            playback.durationMs.coerceAtLeast(0) / MILLIS,
            player.playbackSpeed.toDouble(),
        )
    }

    private companion object {
        val EmptyRect = DpRect(0.dp, 0.dp, 0.dp, 0.dp)
        const val MILLIS = 1_000.0
    }
}

/**
 * Remembers picture in picture for [player] in the window [nsWindow] gives (`TaoPlayerWindow.nsWindow()`).
 * The panel shows [playing] (pass the session's shared status, so it agrees with Now Playing and Connect); its
 * play and pause buttons call [onPlay] and [onPause] (route them through the player session so its state stays
 * right); its close button calls [onStop]. Leaving composition brings the video back.
 */
@Composable
internal fun rememberMacPictureInPicture(
    player: VideoPlayerState,
    nsWindow: () -> Long?,
    playing: () -> Boolean = { player.isPlaying && !player.isLoading },
    onPlay: () -> Unit = { player.play() },
    onPause: () -> Unit = { player.pause() },
    onStop: () -> Unit = { player.pause() },
    onSkip: (seconds: Double) -> Unit = {},
): MacPictureInPicture {
    val pip = remember(player) { MacPictureInPicture(player, nsWindow) }
    val currentPlaying by rememberUpdatedState(playing)
    pip.playing = { currentPlaying() }
    val play by rememberUpdatedState(onPlay)
    val pause by rememberUpdatedState(onPause)
    val stop by rememberUpdatedState(onStop)
    val skip by rememberUpdatedState(onSkip)
    pip.onPlay = { play() }
    pip.onPause = { pause() }
    pip.onStop = { stop() }
    pip.onSkip = { skip(it) }
    if (!pip.isSupported) return pip
    LaunchedEffect(pip) {
        snapshotFlow { (pip.phase == PipPhase.ACTIVE) to currentPlaying() }
            .distinctUntilChanged()
            .collect { (active, playing) ->
                if (active) pip.publish(playing)
            }
    }
    LaunchedEffect(pip) {
        // The panel's progress follows the rate; a periodic update corrects seeks and stalls.
        while (true) {
            delay(PROGRESS_INTERVAL_MS)
            pip.publish(currentPlaying())
        }
    }
    LaunchedEffect(pip) {
        // Nothing tells when the player has its video, so ask until it does.
        snapshotFlow { pip.awaitsVideo }.collectLatest {
            while (pip.awaitsVideo && !pip.enter(pip.videoRect)) delay(VIDEO_INTERVAL_MS)
        }
    }
    DisposableEffect(pip) {
        onDispose { pip.exit() }
    }
    return pip
}

private const val PROGRESS_INTERVAL_MS = 5_000L
private const val VIDEO_INTERVAL_MS = 200L
