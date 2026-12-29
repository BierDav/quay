package quay.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.delay
import quay.ui.shared.tv.RemoteMediaKey
import quay.ui.shared.tv.TV_SEEK_SETTLE_MS

private const val CONTROLS_TIMEOUT_MS = 3_000L
private const val CUE_MS = 960L

/** How soon a second seek the same way adds to the cue of the first, rather than starting a new one. */
private const val SEEK_REPEAT_MS = 650L

/**
 * What the player's HUD shows over [playback]: as playback starts only the title, then (once someone reaches for the
 * player) the whole HUD, which hides again while the video plays and nobody touches it; the open side card, the
 * video's size, and the cue for a seek, volume or size change. The host keeps it with [rememberPlayerHud], so it
 * outlives the screen while the player is away, and drives it from gestures of its own ([seek], [toggle], [zoomTo]).
 */
@Stable
class PlayerHud internal constructor(internal val playback: PlayerPlayback, zoom: MutableState<VideoZoom>) {
    internal var controls by mutableStateOf(true)

    /**
     * As playback starts, the HUD shows only the title, over a shade in its corner; the first touch, key or pointer
     * move brings up the rest.
     */
    internal var titleOnly by mutableStateOf(true)
        private set

    /** Whether only the timeline shows, as a TV remote moves along the video without having brought up the HUD. */
    internal var timelineOnly by mutableStateOf(false)
        private set

    /** Whether a skip is being set at the timeline, which then stays. */
    internal var editing by mutableStateOf(false)

    /** How many HUD parts (top bar, play button, timeline) the pointer is over. */
    internal var hoveredParts by mutableIntStateOf(0)
    internal var scrubbing by mutableStateOf(false)
    internal var panel by mutableStateOf<PlayerPanel?>(null)
    internal var touch by mutableLongStateOf(0)
    internal var cue by mutableStateOf<PlayerCue?>(null)
    private var mutedVolume = 1f

    /** How the video fills the screen; the settings card and the host's gestures (a pinch on Android) change it. */
    private var zoomState by zoom
    val zoom: VideoZoom get() = zoomState

    /** Whether one of the side cards (audio and subtitles, settings, Connect) is open. */
    val panelOpen: Boolean get() = panel != null

    /** Brings up the whole HUD, past the title-only start, for a while: a host's key for it (Android's Menu). */
    fun reveal() {
        timelineOnly = false
        keepUp()
    }

    /** Brings up only the timeline, unless the whole HUD shows already. */
    internal fun revealTimeline() {
        if (!controls || titleOnly) timelineOnly = true
        keepUp()
    }

    /** Keeps what shows for a while longer. */
    internal fun keepUp() {
        titleOnly = false
        controls = true
        touch++
    }

    internal fun hideNow() {
        if (panel == null && !scrubbing && !editing) controls = false
    }

    /** Hides the HUD, or brings the whole of it up while it is hidden or only shows the title: a tap on the video. */
    fun toggle() {
        if (controls && !titleOnly) hideNow() else reveal()
    }

    /** Sets the video's size, saying which it is in a cue; a host's gesture (a pinch, say) picks it. */
    fun zoomTo(mode: VideoZoom) {
        zoomState = mode
        cue = PlayerCue.Zoom(mode, nowMillis())
    }

    internal fun chooseZoom(mode: VideoZoom) {
        zoomState = mode
    }

    /** On a TV, the HUD's buttons that open each panel, so focus goes back to the opener when the panel closes. */
    internal val panelOpeners = PlayerPanel.entries.associateWith { FocusRequester() }

    /** The open panel's card, which a TV remote's focus moves into while the panel shows. */
    internal val panelFocus = FocusRequester()

    /** Whether a TV remote's focus on the player's controls keeps the HUD up: not while it is in a panel. */
    internal fun pinnedBy(onControls: Boolean): Boolean = onControls && panel == null

    internal fun openPanel(next: PlayerPanel) {
        panel = next
        reveal()
    }

    internal fun closePanel() {
        panel = null
        reveal()
    }

    /** The play button, where a TV remote's focus lands when it moves from the video onto the HUD. */
    internal val controlsFocus = FocusRequester()

    /** The button at the timeline's end, which skips what plays or goes on to the next episode. */
    internal val offerFocus = FocusRequester()

    /** The seeker as a TV remote drives it. */
    internal val seeker = TvSeeker(playback, ::seekTo)

    /** Told of every seek the user makes here: from where, and where to. */
    internal var onSought: (fromMs: Long, toMs: Long) -> Unit = { _, _ -> }

    /** Seeks to [positionMs], as the user asked for on the seeker. */
    internal fun seekTo(positionMs: Long) {
        onSought(playback.positionMs, positionMs)
        playback.seekTo(positionMs)
    }

    internal fun media(key: RemoteMediaKey, close: () -> Unit) {
        when (key) {
            RemoteMediaKey.PLAY_PAUSE -> playback.togglePlay()

            // Where they change something they are the play button, also in the usage data.
            RemoteMediaKey.PLAY -> if (playback.status.showsPause) playback.play() else playback.togglePlay()

            RemoteMediaKey.PAUSE -> if (playback.status.showsPause) playback.togglePlay() else playback.pause()

            RemoteMediaKey.STOP -> close()

            RemoteMediaKey.REWIND, RemoteMediaKey.FAST_FORWARD -> return stepSeeker(key == RemoteMediaKey.FAST_FORWARD)
        }
        reveal()
    }

    /** A TV remote moves the seeker [forward] or back, over nothing but the timeline unless the HUD was up. */
    internal fun stepSeeker(forward: Boolean) {
        seeker.step(forward, nowMillis())
        revealTimeline()
    }

    /** Seeks [by] that much, which a cue at the side it went shows, adding up a quick run of seeks the same way. */
    fun seek(by: Long) {
        if (playback.durationMs <= 0) return
        val from = playback.positionMs
        onSought(from, (from + by).coerceIn(0, playback.durationMs))
        playback.seekBy(by)
        val now = nowMillis()
        val previous = cue as? PlayerCue.Seek
        val repeat = previous?.takeIf { now - it.at < SEEK_REPEAT_MS && (it.millis > 0) == (by > 0) }
        cue = PlayerCue.Seek((repeat?.millis ?: 0) + by, now)
        if (controls) touch++
    }

    internal fun changeVolume(by: Float) {
        playback.volume = (playback.volume + by).coerceIn(0f, 1f)
        cue = PlayerCue.Volume(playback.volume, nowMillis())
    }

    internal fun toggleMute() {
        if (playback.volume > 0f) {
            mutedVolume = playback.volume
            playback.volume = 0f
        } else {
            playback.volume = mutedVolume.takeIf { it > 0f } ?: 1f
        }
        cue = PlayerCue.Volume(playback.volume, nowMillis())
    }

    /** Picture in picture took the video: nothing of the HUD is to come back with it but what it shows anyway. */
    internal fun clearForVideoOnly() {
        panel = null
        cue = null
    }
}

/** The HUD over [playback]; see [PlayerHud]. The video's size carries on to the next episode's session. */
@Composable
fun rememberPlayerHud(playback: PlayerPlayback): PlayerHud {
    val zoom = remember { mutableStateOf(VideoZoom.FIT) }
    return remember(playback) { PlayerHud(playback, zoom) }
}

@Composable
internal fun PlayerHudEffects(hud: PlayerHud, videoOnly: Boolean) {
    // The HUD hides shortly after the last touch, key or pointer move while the video plays, unless the pointer rests
    // on it; paused or stalled it stays.
    val seeking = hud.seeker.pendingMs
    val playing = hud.playback.status.playing
    val held = hud.panel != null || hud.scrubbing || hud.hoveredParts > 0 || hud.editing || seeking != null
    LaunchedEffect(hud.touch, held, playing, videoOnly) {
        if (playing && !held && !videoOnly) {
            val touch = hud.touch
            delay(CONTROLS_TIMEOUT_MS)
            // A key pressed since the last frame restarts this effect only with the next one, but it counts already.
            if (hud.touch == touch) hud.controls = false
        } else {
            hud.controls = true
        }
    }
    LaunchedEffect(hud.cue) {
        if (hud.cue != null) {
            delay(CUE_MS)
            hud.cue = null
        }
    }
    LaunchedEffect(videoOnly) { if (videoOnly) hud.clearForVideoOnly() }
    // Playback failed: the whole HUD comes up, with the error card under the play button, even as playback starts.
    val failing = hud.playback.error != null
    LaunchedEffect(failing) { if (failing) hud.reveal() }
    // A TV remote's run of presses on the seeker seeks once, as soon as the remote rests.
    LaunchedEffect(seeking, hud.seeker.presses) {
        if (seeking != null) {
            delay(TV_SEEK_SETTLE_MS)
            hud.seeker.commit()
        }
    }
}
