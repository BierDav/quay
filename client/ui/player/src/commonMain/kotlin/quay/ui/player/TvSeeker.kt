package quay.ui.player

import androidx.compose.runtime.Stable
import androidx.compose.ui.focus.FocusRequester
import quay.ui.shared.tv.TvSeek

/**
 * The seeker as a TV remote drives it. Focus on it ([focus]), the D-pad's left and right [step] the thumb along the
 * video, by more the longer a key is held, and the video follows once the remote rests ([commit]): one seek for a
 * whole run of presses.
 */
@Stable
internal class TvSeeker(playback: PlayerPlayback, seekTo: (Long) -> Unit) {
    val focus = FocusRequester()

    private val seek = TvSeek({ playback.positionMs }, { playback.durationMs }, seekTo)

    /** Where the thumb has been moved to and the video hasn't followed yet; null while it shows the playhead. */
    val pendingMs: Long? get() = seek.pendingMs

    /** How far a single press goes. */
    val stepMs: Long get() = seek.stepMs

    /** Counts presses, so the wait for the remote to rest starts over on each. */
    val presses: Int get() = seek.presses

    /** Moves the thumb one step [forward] or back; [now] in milliseconds tells a held key from separate presses. */
    fun step(forward: Boolean, now: Long) = seek.step(forward, now)

    /** Seeks the video to the thumb, if the remote moved it. */
    fun commit() = seek.commit()
}
