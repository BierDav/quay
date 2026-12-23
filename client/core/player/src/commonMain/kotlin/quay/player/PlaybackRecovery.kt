package quay.player

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import quay.data.download.DownloadHttpException
import kotlin.time.Clock

/** Why playback stopped, as far as the player can tell; what the error card under the play button says. */
enum class PlaybackFailure(val message: String) {
    /** The server can't be reached: no network, or it is down. */
    OFFLINE("Can't reach the server"),

    /** The server answered with an error of its own. */
    SERVER("The server ran into a problem"),

    /** The server no longer accepts the stream's link; the next try asks for a new one. */
    EXPIRED("The stream's link expired"),

    /** The browser has no decoder for the video. Trying again does not help, but does no harm either. */
    UNSUPPORTED("This browser can't play HEVC video"),

    /** The player could not decode the picture or the sound, and neither when it tried again. */
    FORMAT("This device can't play the video's format"),

    /** Anything else: the stream or the player stopped. */
    STREAM("Playback stopped"),
}

/** The video is in a format this device has no decoder for. */
class UnsupportedVideoException : Exception("No decoder for the video.")

/**
 * Which [PlaybackFailure] [error] is, from its HTTP status where it carries one and the kind of exception otherwise. A
 * guess for the message only: every failure is tried again the same way.
 */
fun playbackFailureOf(error: Throwable): PlaybackFailure {
    var cause: Throwable? = error
    while (cause != null) {
        if (cause is UnsupportedVideoException) return PlaybackFailure.UNSUPPORTED
        httpStatusOf(cause)?.let { return playbackFailureOfStatus(it) }
        val name = cause::class.simpleName.orEmpty()
        val message = cause.message.orEmpty()
        if (OFFLINE_HINTS.any { name.contains(it, ignoreCase = true) || message.contains(it, ignoreCase = true) }) {
            return PlaybackFailure.OFFLINE
        }
        cause = cause.cause?.takeIf { it !== cause }
    }
    // The apps' playback call refuses a failed answer with this message.
    return if (error.message == START_REFUSED) PlaybackFailure.SERVER else PlaybackFailure.STREAM
}

/** Which [PlaybackFailure] an HTTP [status] the server answered with is. */
fun playbackFailureOfStatus(status: Int): PlaybackFailure = when (status) {
    401, 403, 410 -> PlaybackFailure.EXPIRED
    in 500..599 -> PlaybackFailure.SERVER
    else -> PlaybackFailure.STREAM
}

private fun httpStatusOf(error: Throwable): Int? = (error as? DownloadHttpException)?.status

private const val START_REFUSED = "Could not start playback."

/** Exception names and messages that mean the server could not be reached at all. */
private val OFFLINE_HINTS = listOf(
    "UnknownHost",
    "UnresolvedAddress",
    "ConnectException",
    "NoRouteToHost",
    "SocketTimeout",
    "ConnectTimeout",
    "HttpRequestTimeout",
    "Network is unreachable",
    "Failed to fetch",
    "Fail to fetch",
    "NetworkError",
)

/**
 * Keeps a player trying to play after an error for as long as it stays open: it never gives up and never closes the
 * player. Each failure ([fail]) schedules the next try ([retry]) after a growing pause ([delaysMs]: 1, 2, 4 and 8
 * seconds, then every 15), from where playback stood when it first failed ([resumeMs]); the session opens the stream
 * afresh for it, with a new link. Once the stream plays again ([recovered]) the error goes; the pauses start short
 * again only after it has played for [stableMs], so a stream that keeps failing at once is not hammered.
 *
 * What it says is Compose state, for the error card: [failure], and when the next try starts ([nextRetryAtMs], null
 * while one runs).
 */
@Stable
class PlaybackRecovery(
    private val scope: CoroutineScope,
    private val delaysMs: List<Long> = RETRY_DELAYS_MS,
    private val stableMs: Long = STABLE_MS,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    /** Opens the stream again, from [resumeMs] where it is known and as a fresh start otherwise. */
    private val retry: (resumeMs: Long?) -> Unit,
) {
    init {
        require(delaysMs.isNotEmpty()) { "No retry delays" }
    }

    /** Why playback stopped; null while it plays (or opens for the first time). */
    var failure by mutableStateOf<PlaybackFailure?>(null)
        private set

    /** When the next try starts, in [now]'s milliseconds; null while one runs and while nothing failed. */
    var nextRetryAtMs by mutableStateOf<Long?>(null)
        private set

    /** How many tries in a row failed since the stream last played for a while. */
    var attempts by mutableIntStateOf(0)
        private set

    /**
     * Where each try resumes: where playback stood when it first failed, or where the user seeked to since; null
     * when it failed before it knew (opening the stream for the first time), so a try starts as a fresh open would.
     */
    var resumeMs by mutableStateOf<Long?>(null)
        private set

    val failing: Boolean get() = failure != null

    private var pending: Job? = null
    private var steady: Job? = null

    /**
     * Playback stopped on [kind] at [positionMs] (null when unknown): it tries again after the next pause, unless a
     * try is already waiting. Only the first failure in a row says where to resume; a try that fails has not played.
     */
    fun fail(kind: PlaybackFailure, positionMs: Long? = null) {
        if (failure == null && positionMs != null) resumeMs = positionMs.coerceAtLeast(0)
        failure = kind
        steady?.cancel()
        steady = null
        if (pending != null) return
        val wait = delaysMs[attempts.coerceAtMost(delaysMs.lastIndex)]
        attempts++
        nextRetryAtMs = now() + wait
        pending = scope.launch {
            delay(wait)
            startTry()
        }
    }

    /** Tries again at once rather than after the pause: the user pressed play. Does nothing while nothing failed. */
    fun retryNow() {
        if (failure == null) return
        pending?.cancel()
        startTry()
    }

    /** Moves where the next try resumes; a seek while playback fails. */
    fun seekTo(positionMs: Long) {
        if (failure != null) resumeMs = positionMs.coerceAtLeast(0)
    }

    /**
     * The stream plays again, opened at [startedAtMs]: the error goes, and once it has played for a while the pauses
     * start short again. A seek since the try opened, which only moved [resumeMs], goes to [seek] first, so playback
     * stands where the user asked rather than jumping back.
     */
    fun recovered(startedAtMs: Long?, seek: (positionMs: Long) -> Unit) {
        if (failure == null) return
        resumeMs?.takeIf { it != startedAtMs }?.let(seek)
        failure = null
        resumeMs = null
        nextRetryAtMs = null
        pending?.cancel()
        pending = null
        steady?.cancel()
        steady = scope.launch {
            delay(stableMs)
            attempts = 0
        }
    }

    private fun startTry() {
        pending = null
        nextRetryAtMs = null
        retry(resumeMs)
    }

    companion object {
        /** The pauses between tries: short at first, then every 15 seconds for as long as the player is open. */
        val RETRY_DELAYS_MS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)

        /** How long the stream must play before a new failure starts the pauses short again. */
        const val STABLE_MS = 30_000L
    }
}
