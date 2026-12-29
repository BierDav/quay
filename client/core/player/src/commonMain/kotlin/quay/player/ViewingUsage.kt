package quay.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import quay.telemetry.Usage
import quay.telemetry.UsageSession
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Reports how long and how well [subject] is watched (`usage.viewing`), in pieces of at most [Usage.PIECE], and what
 * the user does in the player (`usage.player`). Only what happens while the profile that watches shares it is measured
 * ([renew]). Not thread-safe: call it from the player's thread.
 */
internal class ViewingUsage(
    private val subject: PlaybackSubject,
    private val clock: TimeSource,
    private val positionMs: () -> Long,
    private val durationMs: () -> Long,
    private val details: () -> Map<String, Any>,
) {
    @OptIn(ExperimentalUuidApi::class)
    private val id = Uuid.random().toString()
    private var scope: CoroutineScope? = null
    private var session: UsageSession? = allowed()

    /** Since when it is measured; null if from before it was opened. */
    private var since: TimeMark? = null
    private var playingSince: TimeMark? = null
    private var played = Duration.ZERO
    private var first = true
    private var closed = false

    private var startup: Duration? = null
    private var stalls = 0
    private var stalled = Duration.ZERO

    private var seekFrom = 0L
    private var seekTo = 0L
    private var seeking: Job? = null

    init {
        Usage.playerOpen(true)
    }

    fun follow(scope: CoroutineScope) {
        this.scope = scope
        scope.launch { Usage.session.collect { renew() } }
        scope.launch {
            while (true) {
                delay(Usage.PIECE)
                piece(last = false)
            }
        }
    }

    /**
     * Starts measuring afresh when what may be reported has changed: what was watched before the profile shared it is
     * nobody's business, and neither is it what the next profile watched.
     */
    private fun renew() {
        val now = allowed()
        if (now === session) return
        session = now
        since = clock.markNow()
        seeking?.cancel()
        seeking = null
        startup = null
        forget()
        if (playingSince != null) playingSince = clock.markNow()
    }

    private fun allowed() = Usage.session.value?.takeIf { it.profileId == subject.profileId }

    private fun forget() {
        played = Duration.ZERO
        stalls = 0
        stalled = Duration.ZERO
    }

    /** What the player does now; only the time it plays counts. */
    fun update(phase: PlaybackPhase) {
        val plays = phase == PlaybackPhase.PLAYING && !closed
        if (plays == (playingSince != null)) return
        count()
        playingSince = if (plays) clock.markNow() else null
    }

    fun waited(wait: PlaybackWait) {
        renew()
        // It began before that.
        if (since?.let { wait.duration > it.elapsedNow() } == true) return
        when (wait) {
            is PlaybackWait.Startup -> startup = wait.duration

            is PlaybackWait.Stall -> {
                stalls++
                stalled += wait.duration
            }
        }
    }

    /** The user did [action] in the player; [detail] says what they chose. */
    fun acted(action: String, detail: String? = null, attributes: Map<String, Any> = emptyMap()) {
        renew()
        session?.happened(
            "usage.player",
            about() + buildMap {
                put("action", action)
                detail?.let { put("detail", it) }
                put("position_s", positionMs() / 1_000)
                putAll(attributes)
            },
        )
    }

    /** The user sought. Seeks in quick succession, such as from holding a key, are one. */
    fun sought(fromMs: Long, toMs: Long) {
        renew()
        if (seeking == null) seekFrom = fromMs
        seekTo = toMs
        seeking?.cancel()
        seeking = scope?.launch {
            delay(SEEK_REST)
            reportSeek()
        }
    }

    private fun reportSeek() {
        renew()
        if (seeking == null) return
        seeking?.cancel()
        seeking = null
        val attributes = mapOf("position_s" to seekFrom / 1_000, "to_s" to seekTo / 1_000)
        acted("seek", if (seekTo >= seekFrom) "forward" else "back", attributes)
    }

    fun close() {
        if (closed) return
        reportSeek()
        count()
        playingSince = null
        closed = true
        piece(last = true)
        Usage.playerOpen(false)
    }

    private fun count() {
        renew()
        val since = playingSince ?: return
        played += since.elapsedNow()
        playingSince = clock.markNow()
    }

    /** Reports what was watched since the last piece. Paused all along, there is nothing to say until the end. */
    private fun piece(last: Boolean) {
        count()
        val session = session ?: return
        if (!last && played == Duration.ZERO) return
        val duration = durationMs()
        val attributes = about() + Usage.originOf(subject.titleId) + details() + buildMap {
            put("first", first)
            put("last", last)
            put("position_s", positionMs() / 1_000)
            if (duration > 0) {
                val share = (positionMs() * PERCENT / duration).coerceIn(0, PERCENT)
                put("duration_s", duration / 1_000)
                put("percent", share)
                put("finished", share >= FINISHED)
            }
            startup?.let { put("startup_ms", it.inWholeMilliseconds) }
            put("stalls", stalls)
            put("stalled_ms", stalled.inWholeMilliseconds)
        }
        session.lasted("usage.viewing", played, attributes)
        first = false
        forget()
    }

    private fun about(): Map<String, Any> = subject.attributes() + buildMap {
        put("viewing", id)
        subject.titleId?.let { put("title.id", it) }
        put("title.name", subject.title)
    }

    private companion object {
        val SEEK_REST = 2.seconds
        const val PERCENT = 100L

        /** From here on a video counts as watched, as its progress does. */
        const val FINISHED = 90L
    }
}
