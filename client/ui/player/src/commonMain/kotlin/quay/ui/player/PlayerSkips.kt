package quay.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.StringResource
import quay.data.model.MarkerKind
import quay.data.sync.ProfileSyncStore
import quay.data.video.SkipContribution
import quay.data.video.VideoSkip
import quay.data.video.VideoSkips
import quay.telemetry.Usage
import quay.ui.resources.Res
import quay.ui.resources.skip_accepted
import quay.ui.resources.skip_bad_end
import quay.ui.resources.skip_bad_start
import quay.ui.resources.skip_credits
import quay.ui.resources.skip_intro
import quay.ui.resources.skip_offline
import quay.ui.resources.skip_old_remains
import quay.ui.resources.skip_preview
import quay.ui.resources.skip_recap
import quay.ui.resources.skip_refused
import quay.ui.resources.skip_remove_failed
import quay.ui.resources.skip_removed
import quay.ui.resources.skip_review
import quay.ui.resources.skip_save_failed
import quay.ui.resources.skip_saved

/** What a skip of this kind is called; the credits are SkipDB's outro. */
internal val MarkerKind.label: StringResource
    get() = when (this) {
        MarkerKind.INTRO -> Res.string.skip_intro
        MarkerKind.RECAP -> Res.string.skip_recap
        MarkerKind.OUTRO -> Res.string.skip_credits
        MarkerKind.PREVIEW, MarkerKind.UNKNOWN -> Res.string.skip_preview
    }

/** Whether skips of this kind usually run to the end of the video. */
private val MarkerKind.runsToEnd: Boolean get() = this == MarkerKind.OUTRO || this == MarkerKind.PREVIEW

/**
 * A skip being set: from [startMs], until [endMs] once that is known. [endGuessed] says the end was filled in rather
 * than marked, so choosing another [kind] fills in that one's. [original] is the skip it changes, if any.
 */
internal data class SkipDraft(
    val kind: MarkerKind,
    val startMs: Long,
    val endMs: Long? = null,
    val endGuessed: Boolean = false,
    val original: VideoSkip? = null,
) {
    /** Whether there is anything to save: a new skip, or another kind, start or end for the [original]. */
    val changed: Boolean
        get() = original == null || original.kind != kind || original.startMs != startMs || original.endMs != endMs
}

/** What became of saving a skip, in words; [failed] when something is left to do. */
internal data class SkipNote(
    val text: StringResource,
    val failed: Boolean = false,
    val kind: MarkerKind? = null,
    val reason: String? = null,
)

/**
 * The parts of the playing video to skip, and, once the profile turned on the SkipDB tools ([tools]), setting them:
 *
 * - [markStart] marks where playback is and fills in the end where it can: the video's end for the credits, else as
 *   far on as the same skip is long in the show's nearest episode. Without one to go by, [markEnd] marks it.
 * - Skipping something by hand offers just that as a skip ([suggestion]); [takeSuggestion] takes it.
 * - A skip whose start and end are known plays at once as it would be skipped ([tryOut]): the last moments before it,
 *   then those after it. Every change to it ([nudgeStart], [nudgeEnd], [nextKind]) plays it again.
 * - [save] sets it for everyone on the server, and contributes it to SkipDB if asked to.
 *
 * [rememberPlayerSkips] keeps it.
 */
@Stable
class PlayerSkips internal constructor(
    private val store: ProfileSyncStore,
    private val videoId: String,
    private val playback: PlayerPlayback,
    parent: CoroutineScope,
) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))

    /** The video's skips, in the order they come. */
    internal var all by mutableStateOf<List<VideoSkip>>(emptyList())
        private set

    /** The skip playback is in now, unless it runs to the video's end, where there is nothing left to skip to. */
    internal val current: VideoSkip? by derivedStateOf {
        val position = playback.positionMs
        all.lastOrNull { position in it && it.endMs < playback.durationMs }
    }

    /** The skip playback is in now, wherever that ends; the tools change it. */
    internal val here: VideoSkip? by derivedStateOf { playback.positionMs.let { at -> all.lastOrNull { at in it } } }

    /** Where the credits start, for offering the next episode there; null without a skip that says so. */
    val outroStartMs: Long? get() = all.firstOrNull { it.kind == MarkerKind.OUTRO }?.startMs

    /** Whether the tools that set skips show; null until the profile's setting is read. */
    internal var tools by mutableStateOf<Boolean?>(null)
        private set

    /** The last choice made with [showTools] is not saved to the profile, so it holds until the app restarts. */
    internal var toolsUnsaved by mutableStateOf(false)
        private set

    /** Whether the server passes skips on to SkipDB. */
    internal var canContribute by mutableStateOf(false)
        private set

    /** The skip being set; null while none is. */
    internal var draft by mutableStateOf<SkipDraft?>(null)
        private set

    /** Whether a skip is being set, which keeps the timeline up and the next episode waiting. */
    val editing: Boolean get() = draft != null

    /** What was just skipped by hand, offered as a skip for a while. */
    internal var suggestion by mutableStateOf<LongRange?>(null)
        private set

    /** Whether the [draft] plays as it would be skipped right now. */
    internal var tryingOut by mutableStateOf(false)
        private set
    internal var saving by mutableStateOf(false)
        private set

    /** What became of the last thing asked for, for a moment. */
    internal var note by mutableStateOf<SkipNote?>(null)
        private set

    /** Keeps up with the synced skips and the profile's setting, for as long as the player shows. */
    internal suspend fun follow() = coroutineScope {
        launch { store.skips.of(videoId).collect { all = it } }
        launch {
            store.skipTools.enabled.collectLatest { on ->
                tools = on
                if (on) canContribute = store.skips.canContribute() else discard()
            }
        }
    }

    internal fun close() = scope.cancel()

    /** Skips to the end of what plays now. */
    internal fun skip() {
        current?.let {
            val attributes = mapOf("action" to "skip", "detail" to it.kind.name.lowercase(), "video.id" to videoId)
            Usage.happened("usage.player", attributes)
            playback.seekTo(it.endMs)
        }
    }

    /** Shows the tools, or not, on all the profile's devices. */
    internal fun showTools(on: Boolean) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { toolsUnsaved = !store.skipTools.set(on) }
    }

    private val seeks = SeekRun()
    private var suggesting: Job? = null

    /** The user sought from [fromMs] to [toMs]: skipping something by hand, perhaps, which [suggestion] then offers. */
    internal fun sought(fromMs: Long, toMs: Long) {
        if (tools != true || editing) return
        val skipped = seeks.add(fromMs, toMs, nowMillis())
        suggesting?.cancel()
        suggestion = skipped?.takeIf { range -> all.none { it.startMs < range.last && it.endMs > range.first } }
        if (suggestion == null) return
        suggesting = scope.launch {
            delay(SUGGESTION_MS)
            suggestion = null
        }
    }

    /** Makes what was just skipped by hand a skip. */
    internal fun takeSuggestion() {
        val skipped = suggestion ?: return
        open(SkipDraft(kindsAt(skipped.first).first(), skipped.first, skipped.last))
        tryOut()
    }

    /** A skip starts here; its end is filled in where there is something to go by. A second time moves its start. */
    internal fun markStart() {
        val here = playback.positionMs
        val open = draft
        if (open != null) {
            change(open.copy(startMs = here), Res.string.skip_bad_start)
            return
        }
        val started = SkipDraft(kindsAt(here).first(), here)
        open(started)
        scope.launch { fillEnd(started) }
    }

    /** The skip ends here. */
    internal fun markEnd() {
        val open = draft ?: return
        change(open.copy(endMs = playback.positionMs, endGuessed = false), Res.string.skip_bad_end)
    }

    /** Changes the skip that plays now. */
    internal fun edit(skip: VideoSkip) =
        open(SkipDraft(skip.kind, skip.startMs, skip.endMs.coerceAtMost(playback.durationMs), original = skip))

    /** The skip is of the next kind; those likely where it starts come first. */
    internal fun nextKind() {
        val open = draft ?: return
        val kinds = kindsAt(open.startMs)
        val next = open.copy(kind = kinds[(kinds.indexOf(open.kind) + 1) % kinds.size])
        draft = next
        if (next.endMs == null || next.endGuessed) {
            stopTrying()
            val unended = next.copy(endMs = null, endGuessed = false)
            draft = unended
            scope.launch { fillEnd(unended) }
        }
    }

    private val nudges = NudgeRun()

    /** Moves the start a little [later] or earlier, by more the longer it is held. */
    internal fun nudgeStart(later: Boolean) {
        val open = draft ?: return
        val latest = (open.endMs ?: playback.durationMs) - MIN_SKIP_MS
        val start = open.startMs + nudges.step(later, nowMillis())
        nudged(open.copy(startMs = start.coerceIn(0, latest.coerceAtLeast(0))))
    }

    /** Moves the end a little [later] or earlier, by more the longer it is held. */
    internal fun nudgeEnd(later: Boolean) {
        val open = draft ?: return
        val end = (open.endMs ?: return) + nudges.step(later, nowMillis())
        val duration = playback.durationMs
        val earliest = (open.startMs + MIN_SKIP_MS).coerceAtMost(duration)
        nudged(open.copy(endMs = end.coerceIn(earliest, duration), endGuessed = false))
    }

    /** Gives up setting the skip, or changing it. */
    internal fun discard() {
        if (draft == null) return
        stopTrying()
        note = null
        finish()
    }

    /** Puts the tools away, and plays on if only [tryOut] paused. */
    private fun finish() {
        draft = null
        if (resumesAfter) playback.play()
        resumesAfter = false
    }

    private fun open(started: SkipDraft) {
        suggesting?.cancel()
        suggestion = null
        note = null
        draft = started
    }

    /** Takes [changed] and plays it, unless it would end before it starts, which [otherwise] says. */
    private fun change(changed: SkipDraft, otherwise: StringResource) {
        val end = changed.endMs
        if (end != null && end - changed.startMs < MIN_SKIP_MS) {
            say(SkipNote(otherwise, failed = true))
            return
        }
        note = null
        draft = changed
        if (end != null) tryOut()
    }

    /** Takes [changed] and plays it once the nudging rests. */
    private fun nudged(changed: SkipDraft) {
        draft = changed
        note = null
        if (changed.endMs != null) tryOut(after = NUDGE_REST_MS)
    }

    /** Fills in where [started] ends, unless it changed meanwhile. */
    private suspend fun fillEnd(started: SkipDraft) {
        val duration = playback.durationMs
        val end = if (started.kind.runsToEnd) {
            duration
        } else {
            store.skips.usualLengthMs(videoId, started.kind)?.let { started.startMs + it }?.takeIf { it < duration }
        }
        if (end == null || end - started.startMs < MIN_SKIP_MS || draft != started) return
        draft = started.copy(endMs = end, endGuessed = true)
        tryOut()
    }

    /**
     * The kinds a skip that starts at [positionMs] can be, the likeliest first: an intro or recap in the first half of
     * the video, credits or a preview in the second, and of the two the one the video does not have yet.
     */
    private fun kindsAt(positionMs: Long): List<MarkerKind> {
        val early = listOf(MarkerKind.INTRO, MarkerKind.RECAP)
        val late = listOf(MarkerKind.OUTRO, MarkerKind.PREVIEW)
        val likely = if (positionMs * 2 < playback.durationMs) early else late
        val had = all.map { it.kind } - setOfNotNull(draft?.original?.kind)
        return likely.sortedBy { it in had } + (VideoSkips.KINDS - likely.toSet())
    }

    private var trying: Job? = null

    /** Whether the video was paused before the skip was tried out, and is to be again after. */
    private var pausedBefore = false

    /** Whether trying out a skip to the video's end paused a video that is to play on once the skip is set. */
    private var resumesAfter = false

    /**
     * Plays the skip as it would be skipped: from shortly before its start, on past its end. It gives way as soon as
     * the user seeks or pauses.
     */
    internal fun tryOut(after: Long = 0) {
        val skip = draft ?: return
        val end = skip.endMs ?: return
        if (trying?.isActive != true) pausedBefore = !playback.status.playWhenReady && !resumesAfter
        trying?.cancel()
        trying = scope.launch {
            delay(after)
            tryingOut = true
            try {
                playSkipped(skip.startMs, end)
            } finally {
                tryingOut = false
            }
        }
    }

    private suspend fun playSkipped(startMs: Long, endMs: Long) {
        val leadIn = (startMs - TRY_LEAD_MS).coerceAtLeast(0)
        playback.seekTo(leadIn)
        playback.play()
        if (startMs > leadIn && !playUntil(startMs, from = leadIn)) return
        val duration = playback.durationMs
        if (endMs >= duration - TRY_TAIL_MS) {
            // Skipped to the very end, there is nothing left to show but where it stops.
            resumesAfter = !pausedBefore
            playback.pause()
            playback.seekTo(startMs)
            return
        }
        playback.seekTo(endMs)
        if (playUntil(endMs + TRY_TAIL_MS, from = endMs) && pausedBefore) playback.pause()
    }

    /**
     * Waits for playback, sought to [from], to reach [target]; false when the user paused or went elsewhere meanwhile.
     * Players say where they are a few times a second at best, so in between the clock counts on.
     */
    private suspend fun playUntil(target: Long, from: Long): Boolean {
        val range = (from - TRY_SLACK_MS)..(target + TRY_SLACK_MS)
        if (!awaitLanding(range.first until target)) return false
        var said = playback.status.positionMs
        var reached = said.toFloat()
        while (true) {
            val status = playback.status
            if (status.positionMs !in range || !status.playWhenReady) return false
            if (status.positionMs != said) {
                said = status.positionMs
                reached = said.toFloat()
            }
            if (reached >= target) return true
            delay(TRY_TICK_MS)
            if (status.playing) reached += TRY_TICK_MS * playback.speed
        }
    }

    /**
     * Waits for a seek to play somewhere in [range]; until it lands, the player still says where it was before. False
     * when it doesn't, or the user paused it.
     */
    private suspend fun awaitLanding(range: LongRange): Boolean = withTimeoutOrNull(TRY_WAIT_MS) {
        var started = false
        while (!playback.status.playing || playback.status.positionMs !in range) {
            if (started && !playback.status.playWhenReady) return@withTimeoutOrNull false
            started = started || playback.status.playWhenReady
            delay(TRY_TICK_MS)
        }
        true
    } ?: false

    /** Stops trying the skip out, with the video paused again if it was before. */
    private fun stopTrying() {
        if (trying?.isActive == true && pausedBefore) playback.pause()
        trying?.cancel()
        trying = null
    }

    /** What came of asking the server for something, and the draft to go on with; none once it is done. */
    private class Outcome(val note: SkipNote, val draft: SkipDraft? = null)

    /** Sets the skip for everyone on the server, and with [contribute] sends it to SkipDB for everyone there. */
    internal fun save(contribute: Boolean) {
        val open = draft ?: return
        val end = open.endMs ?: return
        ask(open) { save(open, VideoSkip(open.kind, open.startMs, end, manual = true), contribute) }
    }

    /** Removes the skip being changed, if it was set by hand. */
    internal fun remove() {
        val open = draft ?: return
        val original = open.original?.takeIf { it.manual } ?: return
        ask(open) {
            if (store.skips.remove(videoId, original.kind)) {
                Outcome(SkipNote(Res.string.skip_removed, kind = original.kind))
            } else {
                Outcome(SkipNote(Res.string.skip_remove_failed, failed = true), open)
            }
        }
    }

    /** Has the server do [work] for the draft [open], one thing at a time, and shows what came of it. */
    private fun ask(open: SkipDraft, work: suspend () -> Outcome) {
        if (saving) return
        stopTrying()
        saving = true
        note = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val outcome = try {
                // The player may close right after, which is no reason to give up half way.
                withContext(NonCancellable) { work() }
            } finally {
                saving = false
            }
            ensureActive()
            say(outcome.note)
            // Given up or changed meanwhile, the draft is not the one this is about any more.
            if (draft != open) return@launch
            if (outcome.draft == null) finish() else draft = outcome.draft
        }
    }

    private suspend fun save(open: SkipDraft, skip: VideoSkip, contribute: Boolean): Outcome {
        if (open.changed && !store.skips.save(videoId, skip)) {
            return Outcome(SkipNote(Res.string.skip_save_failed, failed = true), open)
        }
        // Changed to another kind, it is not the old one any more.
        val old = open.original?.takeIf { it.manual && it.kind != skip.kind }
        if (old != null && !store.skips.remove(videoId, old.kind)) {
            return Outcome(SkipNote(Res.string.skip_old_remains, failed = true, kind = old.kind), open)
        }
        if (!contribute) return Outcome(SkipNote(Res.string.skip_saved, kind = skip.kind))
        return when (val answer = store.skips.contribute(videoId, skip.kind)) {
            is SkipContribution.Accepted -> {
                val text = if (answer.pending) Res.string.skip_review else Res.string.skip_accepted
                Outcome(SkipNote(text))
            }

            is SkipContribution.Refused -> {
                val text = if (answer.reason == null) Res.string.skip_offline else Res.string.skip_refused
                val note = SkipNote(text, failed = true, reason = answer.reason)
                Outcome(note, open.copy(original = skip))
            }
        }
    }

    private var forgetting: Job? = null

    private fun say(said: SkipNote) {
        note = said
        forgetting?.cancel()
        forgetting = scope.launch {
            delay(if (said.failed) FAILED_NOTE_MS else NOTE_MS)
            note = null
        }
    }
}

/** Seeks shortly after one another, taken together: where they set out from and where they got to. */
private class SeekRun {
    private var fromMs = 0L
    private var at = Long.MIN_VALUE

    /** Adds a seek at [now]; returns what the run skipped, if that is as long as something one would skip. */
    fun add(fromMs: Long, toMs: Long, now: Long): LongRange? {
        if (at == Long.MIN_VALUE || now - at > RUN_GAP_MS) this.fromMs = fromMs
        at = now
        return (this.fromMs..toMs).takeIf { toMs - this.fromMs in SUGGESTED_LENGTH_MS }
    }

    private companion object {
        const val RUN_GAP_MS = 6_000L

        /** A single ten-second jump is no intro, and nobody skips more than five minutes of one. */
        val SUGGESTED_LENGTH_MS = 15_000L..300_000L
    }
}

/** How far each press moves a skip's start or end: half a second, and two once the presses keep coming. */
private class NudgeRun {
    private var at = Long.MIN_VALUE
    private var presses = 0

    fun step(later: Boolean, now: Long): Long {
        presses = if (at != Long.MIN_VALUE && now - at < HELD_GAP_MS) presses + 1 else 0
        at = now
        val step = if (presses >= HELD_PRESSES) 2_000L else 500L
        return if (later) step else -step
    }

    private companion object {
        const val HELD_GAP_MS = 400L
        const val HELD_PRESSES = 6
    }
}

/** The shortest skip worth a press. */
private const val MIN_SKIP_MS = 1_000L

/** How long what was skipped by hand is offered as a skip. */
private const val SUGGESTION_MS = 15_000L

/** Trying out a skip plays this much before it and after it, once the last nudge is [NUDGE_REST_MS] ago. */
internal const val TRY_LEAD_MS = 2_000L
internal const val TRY_TAIL_MS = 2_500L
private const val NUDGE_REST_MS = 600L

/** How far off a seek may land, and how long it may take, before trying out a skip gives up on it. */
private const val TRY_SLACK_MS = 1_500L
private const val TRY_WAIT_MS = 10_000L
private const val TRY_TICK_MS = 30L

private const val NOTE_MS = 4_000L
private const val FAILED_NOTE_MS = 8_000L

/** The skips of [videoId] for the player that shows [playback]; see [PlayerSkips]. */
@Composable
fun rememberPlayerSkips(store: ProfileSyncStore, videoId: String, playback: PlayerPlayback): PlayerSkips {
    val scope = rememberCoroutineScope()
    val skips = remember(store, videoId, playback) { PlayerSkips(store, videoId, playback, scope) }
    LaunchedEffect(skips) { skips.follow() }
    DisposableEffect(skips) { onDispose { skips.close() } }
    return skips
}
