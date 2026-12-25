// Nucleus keeps its engine interface (PlaybackEngine, PlaybackSession, SessionListener) and the constructors that
// take one internal. This test-only fake implements them anyway, so the player screen runs on Nucleus's real state
// machine; a Nucleus update that changes them breaks this file's compilation, not the app.
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package quay.ui.player

import dev.nucleusframework.mediaplayer.DefaultVideoPlayerState
import dev.nucleusframework.mediaplayer.MediaPlaybackState
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import kotlinx.coroutines.CoroutineDispatcher

/**
 * A player without video for headless tests of the player screen. Nucleus's own [MediaPlaybackState] and
 * [DefaultVideoPlayerState] run as in the app, on a [PlaybackEngine] that decodes nothing: the test says when the
 * stream is ready, buffers, fails or ends, and where the playhead stands ([FakePlaybackSession]).
 *
 * Pass [newPlayer] to [PlayerScreen], after setting [dispatcher] to the composition's own (that of
 * `rememberCoroutineScope()` in the test's content): Nucleus's engine calls and callbacks then run with the screen's
 * effects, on the test's clock, instead of on threads of their own.
 */
internal class FakePlayer {
    val engine = FakePlaybackEngine()
    lateinit var dispatcher: CoroutineDispatcher

    /** The stream the screen opened last. */
    val session: FakePlaybackSession get() = checkNotNull(engine.sessions.lastOrNull()) { "No stream opened yet" }

    fun newPlayer(): VideoPlayerState =
        DefaultVideoPlayerState(MediaPlaybackState(engine, dispatcher, dispatcher, TICK_MS))

    private companion object {
        /** How often Nucleus reads the playhead, in virtual milliseconds. */
        const val TICK_MS = 250L
    }
}

/** Opens a [FakePlaybackSession] for each stream, as AVFoundation or ExoPlayer would open one. */
internal class FakePlaybackEngine : PlaybackEngine {
    val sessions = mutableListOf<FakePlaybackSession>()

    override fun open(uri: String, listener: SessionListener, headers: Map<String, String>): PlaybackSession =
        FakePlaybackSession(uri, listener).also { sessions += it }
}

/**
 * One opened stream. What Nucleus asks of it is recorded ([playing], [seeks], [released]); the test plays the
 * decoder's part with [ready], [buffering], [fail], [advance] and [end].
 */
internal class FakePlaybackSession(val uri: String, private val listener: SessionListener) : PlaybackSession {
    /** Whether Nucleus last told the engine to play. */
    var playing = false
        private set
    var startedAtMs: Long? = null
        private set
    val seeks = mutableListOf<Long>()
    var released = false
        private set

    override var seekableMs: LongRange? = null

    override var positionMs: Long = 0
        private set

    /** The stream opened: [durationMs] long, its first frame [width] × [height]. */
    fun ready(durationMs: Long, width: Int = 1920, height: Int = 1080) {
        listener.onReady(MediaInfo(durationMs, width, height, hasVideo = true, hasAudio = true))
        listener.onVideoSize(width, height)
    }

    /** The engine stalls for media ([on]) or has enough to play again. */
    fun buffering(on: Boolean) = listener.onBuffering(on)

    /** The stream fails, as a segment that answers 404 would. */
    fun fail(kind: SessionErrorKind = SessionErrorKind.Network, message: String = "HTTP 404") =
        listener.onError(kind, message)

    /** The device has no decoder for the picture or the sound. */
    fun failToDecode() = fail(SessionErrorKind.Codec, "no decoder")

    /** Plays on by [ms]; Nucleus sees the new playhead on its next tick. */
    fun advance(ms: Long) {
        positionMs += ms
    }

    fun end() = listener.onEnded()

    /** What the stream has to choose from. */
    fun tracks(tracks: List<MediaTrack>) = listener.onTracks(tracks)

    /** The tracks Nucleus chose, by their ids, and the kinds it left to the engine again, in order. */
    val choices = mutableListOf<String>()

    override fun selectTrack(id: String) {
        choices += id
    }

    override fun clearTrackSelection(type: TrackType) {
        choices += "any ${type.name.lowercase()}"
    }

    override fun play() {
        playing = true
        startedAtMs = positionMs
    }

    override fun pause() {
        playing = false
    }

    override fun seekTo(positionMs: Long) {
        seeks += positionMs
        this.positionMs = positionMs
        listener.onSeekCompleted(positionMs)
    }

    var appliedVolume = 1f
        private set

    override fun setVolume(volume: Float) {
        appliedVolume = volume
    }

    override fun setRate(rate: Float) = Unit

    override fun release() {
        released = true
    }
}
