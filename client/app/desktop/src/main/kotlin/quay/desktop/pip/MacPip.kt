package quay.desktop.pip

import dev.nucleusframework.mediaplayer.DefaultVideoPlayerState
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.VideoPlayerState

/** JNI half of `src/main/macos/PictureInPicture.m`. Call it on the AppKit main thread, where Compose runs. */
internal object MacPip {
    const val EVENT_PLAY = 0
    const val EVENT_PAUSE = 1
    const val EVENT_STOP = 2
    const val EVENT_WILL_CLOSE = 3
    const val EVENT_DID_CLOSE = 4
    const val EVENT_SKIP = 5
    const val EVENT_ENTERED = 6

    fun interface Listener {
        /** [value] is the interval in seconds for [EVENT_SKIP], otherwise 0. */
        fun onEvent(event: Int, value: Double)
    }

    external fun pipSupported(): Boolean

    external fun airPlaySupported(): Boolean

    /** Whether Nucleus session [sessionId] is known and has an AVPlayer. */
    external fun hasPlayer(sessionId: Long): Boolean

    /** A retained NSView backed by the session's AVPlayerLayer, or zero if unavailable. */
    external fun createVideoView(sessionId: Long): Long

    external fun setVideoFill(handle: Long, fill: Boolean)

    external fun releaseVideoView(handle: Long)

    /** Temporarily prefers the smaller HLS rendition while seeking to [positionMs]. */
    external fun prepareSeek(sessionId: Long, bandwidth: Double, positionMs: Long)

    /**
     * The bandwidth the last video that streamed from the network reached, in bits a second: next to nothing once
     * requests timed out, 0 while none was measured since the app started.
     */
    external fun streamBandwidth(): Double

    /**
     * Flies session [sessionId]'s video out of [window] (an `NSWindow*`) into the picture in picture panel.
     * [x], [y], [width], [height] are where Compose draws the video, in points from the content view's top
     * left; a zero [width] means the whole content view. The video is letterboxed into that area.
     */
    @Suppress("LongParameterList")
    external fun enter(
        window: Long,
        sessionId: Long,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        playing: Boolean,
        listener: Listener,
    ): Boolean

    /** Flies the video back into its window; [Listener] then gets [EVENT_WILL_CLOSE] and [EVENT_DID_CLOSE]. */
    external fun exit()

    external fun setVideoRect(x: Double, y: Double, width: Double, height: Double)

    external fun setPlayback(playing: Boolean, elapsed: Double, duration: Double, rate: Double)

    external fun airPlayRoutesAvailable(): Boolean

    external fun airPlayStopDetecting()

    external fun airPlayActive(sessionId: Long): Boolean

    /** Whether an AirPlay menu is open. */
    external fun airPlayPickerOpen(): Boolean

    /** Opens the AirPlay menu under [x], [y], [width], [height] (points from the content view's top left). */
    @Suppress("LongParameterList")
    external fun showAirPlayPicker(
        window: Long,
        sessionId: Long,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
    ): Boolean

    /** Opens the AirPlay menu at the cursor, kept inside [window]'s content. */
    external fun showAirPlayPickerAtMouse(window: Long, sessionId: Long): Boolean

    external fun releaseAirPlay(window: Long)
}

/**
 * The id of the Nucleus playback session behind this player (its native `NMSession`, which holds the
 * AVPlayer), or null when nothing is open. Nucleus does not expose it, so this reads its internals:
 * `MediaPlaybackState.session`, else the macOS bridge's session table matched by video output.
 */
@OptIn(InternalMediaPlayerApi::class)
internal fun VideoPlayerState.nativeSessionId(): Long? {
    val playback = (this as? DefaultVideoPlayerState)?.playback ?: return null
    val session = runCatching {
        playback.javaClass.getDeclaredField("session").apply { isAccessible = true }.get(playback)
    }.getOrNull() ?: sessionFromBridge(playback.videoOutput)
    return session?.let(::sessionId)
}

private fun sessionId(session: Any): Long? = runCatching {
    session.javaClass.getMethod("getId").invoke(session) as? Long
}.getOrNull()

/** `MacMediaBridge.sessions` (id to session), which Nucleus keeps by name for its JNI callbacks. */
private fun sessionFromBridge(videoOutput: Any?): Any? = runCatching {
    val bridge = Class.forName("dev.nucleusframework.mediaplayer.macos.MacMediaBridge")
    val table = bridge.getDeclaredField("sessions").apply { isAccessible = true }.get(null) as Map<*, *>
    val live = table.values.filterNotNull()
    live.firstOrNull { session ->
        videoOutput != null && runCatching { session.javaClass.getMethod("getVideoOutput").invoke(session) }
            .getOrNull() === videoOutput
    } ?: live.singleOrNull()
}.getOrNull()
