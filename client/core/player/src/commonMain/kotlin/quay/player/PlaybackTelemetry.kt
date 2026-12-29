package quay.player

import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import quay.telemetry.Telemetry
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** A start or a wait the user asked for (a seek) this long is a problem of its own. */
val SLOW_WAIT: Duration = 3.seconds

/** A stall nobody asked for is one from here on. */
private val LONG_STALL: Duration = 1.seconds

/** What plays, for its reports. */
data class PlaybackSubject(
    val videoId: String,
    val title: String,
    val episode: String?,
    val trailer: Boolean = false,
    /** Whether the player before this one loaded the stream ahead. */
    val loadedAhead: Boolean = false,
    /** Whether it plays from a finished download; known once the stream opened. */
    val downloaded: () -> Boolean = { false },
    val titleId: String? = null,
    /** Who watches; without it, how it is watched isn't reported. */
    val profileId: String? = null,
)

/**
 * Reports one viewing, for a player on any platform: how long the stream took to start, every stall after and what
 * stopped it ([reportWait], [reportFailure]), and how it was watched ([ViewingUsage]). Call it from the player's
 * thread.
 *
 * @param askedAt when the user asked for the video.
 * @param failing whether playback already failed and is trying again ([PlaybackRecovery.failing]).
 * @param details what plays now, such as its resolution, for how it was watched.
 */
class PlaybackReports(
    private val subject: PlaybackSubject,
    askedAt: TimeMark = TimeSource.Monotonic.markNow(),
    positionMs: () -> Long,
    private val failing: () -> Boolean,
    durationMs: () -> Long = { 0 },
    details: () -> Map<String, Any> = { emptyMap() },
) {
    private val viewing = ViewingUsage(subject, TimeSource.Monotonic, positionMs, durationMs, details)
    private val meter = PlaybackMeter(startedAt = askedAt, positionMs = positionMs) {
        reportWait(subject, it)
        viewing.waited(it)
    }

    /** Times the waits of what [reading] says the player shows, until [scope] ends. */
    fun follow(scope: CoroutineScope, reading: () -> PlaybackReading) {
        scope.launch {
            snapshotFlow(reading).collect {
                meter.update(it)
                viewing.update(it.phase)
            }
        }
        viewing.follow(scope)
    }

    /** See [ViewingUsage.acted]. */
    fun acted(action: String, detail: String? = null) = viewing.acted(action, detail)

    /** See [ViewingUsage.sought]. */
    fun sought(fromMs: Long, toMs: Long) = viewing.sought(fromMs, toMs)

    /** See [PlaybackMeter.linked]. */
    fun linked() = meter.linked()

    /** See [PlaybackMeter.asked]. */
    fun asked(cause: StallCause) = meter.asked(cause)

    /** Playback stopped on an error. Reported once: while it keeps failing, each new try says the same. */
    fun failed(kind: PlaybackFailure, detail: String?) {
        if (!failing()) reportFailure(subject, kind, detail)
    }

    /** See [PlaybackMeter.close] and [ViewingUsage.close]. */
    fun close() {
        meter.close()
        viewing.close()
    }
}

/**
 * Reports [wait]: always as a metric (`playback.startup`, `playback.stall`), and as an issue too when it was a bad one,
 * so it comes with the user's replay. See docs/telemetry.md for what to look for.
 */
internal fun reportWait(subject: PlaybackSubject, wait: PlaybackWait) {
    val slow = wait.slow
    val attributes = subject.attributes() + buildMap {
        put("outcome", wait.outcome.name.lowercase())
        put("failures", wait.failures)
        put("slow", slow)
        when (wait) {
            is PlaybackWait.Startup -> wait.link?.let { put("link_ms", it.inWholeMilliseconds) }

            is PlaybackWait.Stall -> {
                put("cause", wait.cause.name.lowercase())
                put("position_s", wait.positionMs / 1_000)
            }
        }
    }
    val name = if (wait is PlaybackWait.Startup) "playback.startup" else "playback.stall"
    Telemetry.distribution(
        name,
        wait.duration.inWholeMilliseconds.toDouble(),
        Telemetry.MILLISECONDS,
        attributes,
    )
    if (!slow) return
    val title = if (wait is PlaybackWait.Startup) "Stream was slow to start" else "Playback stalled"
    Telemetry.problem(name, title, attributes + ("duration_ms" to wait.duration.inWholeMilliseconds))
}

/** Reports that playback stopped on an error; it tries again on its own ([PlaybackRecovery]). */
internal fun reportFailure(subject: PlaybackSubject, failure: PlaybackFailure, detail: String?) = Telemetry.problem(
    "playback.failure.${failure.name.lowercase()}",
    "Playback failed: ${failure.message}",
    subject.attributes() + listOfNotNull(detail?.let { "detail" to it.take(DETAIL_LENGTH) }),
)

internal val PlaybackWait.slow: Boolean
    get() = when (this) {
        is PlaybackWait.Startup -> duration >= SLOW_WAIT

        is PlaybackWait.Stall -> when (cause) {
            StallCause.REBUFFER -> duration >= LONG_STALL

            StallCause.SEEK, StallCause.TRACK -> duration >= SLOW_WAIT

            // The uploader sets the pace.
            StallCause.LIVE_EDGE -> false
        }
    }

internal fun PlaybackSubject.attributes(): Map<String, Any> = buildMap {
    put("video.id", videoId)
    put("video.title", episode?.let { "$title – $it" } ?: title)
    val source = when {
        trailer -> "trailer"
        loadedAhead -> "preloaded"
        downloaded() -> "download"
        else -> "stream"
    }
    put("source", source)
}

/** Sentry cuts a tag off at 200 characters. */
private const val DETAIL_LENGTH = 200
