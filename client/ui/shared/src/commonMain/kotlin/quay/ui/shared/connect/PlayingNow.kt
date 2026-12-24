package quay.ui.shared.connect

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import quay.player.PlayAction
import quay.player.PlaybackStatus
import kotlin.time.Duration

/** What the profile watches at the moment, playing or paused: what "pause" and "continue" are about. */
sealed interface PlayingNow {
    /** Whether it played to its end, so that going on means what comes after it. */
    val finished: Boolean

    /** The player open on this device. */
    data class Here(override val finished: Boolean) : PlayingNow

    /** What another device plays. */
    data class There(val playing: RemotePlayback) : PlayingNow {
        override val finished: Boolean
            get() = playing.run {
                paused && durationSeconds > 0 && positionSeconds >= durationSeconds - END_SLACK_SECONDS
            }
    }
}

/**
 * What the profile watches now, on this device, whose open player stands as [here] says, or on another; null if
 * nothing. Connect lets one device of the profile play, but this one may have missed that it was told to stop: a player
 * that stands still here gives way to another device that plays and, unless it is [inView], to one that is paused too.
 * That one may have been paused long before this device played, though, so [watchedLaterHere] decides between the two.
 * For all that it waits up to [wait] to be online.
 */
suspend fun QuayConnect.playingNow(
    here: PlaybackStatus?,
    inView: Boolean,
    wait: Duration,
    watchedLaterHere: suspend (RemotePlayback) -> Boolean,
): PlayingNow? {
    if (here?.showsPause == true) return PlayingNow.Here(finished = false)
    awaitOnline(wait)
    val finished = here?.onPlay == PlayAction.RESTART
    val hidden = here != null && !inView
    val there = nowPlaying().takeIf { here == null || finished } ?: playsElsewhere(orPaused = hidden)
    val before = there != null && there.paused && hidden && watchedLaterHere(there)
    return there?.takeUnless { before }?.let(PlayingNow::There) ?: here?.let { PlayingNow.Here(finished) }
}

/**
 * What "resume" means where [this] is what the profile watches: a player paused [here] rather than what played to its
 * end on another device, which would start over.
 */
fun PlayingNow.toResume(here: PlaybackStatus?): PlayingNow {
    val pausedHere = here != null && here.onPlay != PlayAction.RESTART
    return if (this is PlayingNow.There && finished && pausedHere) PlayingNow.Here(finished = false) else this
}

/** What another device plays right now, or has paused, also while this one's own player waits for its turn. */
private fun QuayConnect.playsElsewhere(orPaused: Boolean): RemotePlayback? = devices.value
    .firstOrNull { device -> device.id != identity.id && device.playback?.let { orPaused || !it.paused } == true }
    ?.let(::remoteOf)

/** Waits up to [timeout] for this device to be online and to know the others; whether it is. */
suspend fun QuayConnect.awaitOnline(timeout: Duration): Boolean {
    fun knows() = online.value && devices.value.isNotEmpty()
    if (!knows()) withTimeoutOrNull(timeout) { combine(online, devices) { _, _ -> knows() }.first { it } }
    return knows()
}

/** How close to its end a paused video counts as played through; devices report it in their own steps. */
private const val END_SLACK_SECONDS = 1.0
