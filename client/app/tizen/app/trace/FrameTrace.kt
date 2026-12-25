package quay.tizen.scene

import System.Diagnostics.Stopwatch
import System.GC
import kotlin.concurrent.Volatile
import quay.ui.shared.tv.TvExperiment

/** [FrameTrace]'s switches; those from 8 on are [TvExperiment]'s. */
private const val RECORD = 1
private const val WAIT_FOR_GPU = 2
private const val NO_PICTURES = 4

/**
 * What each frame took and why there was one. Only in builds for measuring: patch.py puts this and its calls into the library.
 * Written on the GL thread, read on any. All times are those of CLOCK_MONOTONIC in ns, as in the host's .NET.
 */
object FrameTrace {
    // A frame's row. The times are when that part ended.
    const val KIND = 0 // 1 a frame, 2 a key: START, its end in WORK, its number in ASKED; 3 RowPreparation: START, WORK, how many it did, in BLOCKS those left
    const val START = 1
    const val SETUP = 2 // freed Skia objects, GL state
    const val WORK = 3 // effects and coroutines that waited for the thread
    const val FRAME = 4 // animations, composition, layout
    const val DRAW = 5 // Compose's drawing into Skia
    const val FLUSH = 6 // Skia's work: shaders, textures, GL calls
    const val SUBMIT = 7 // to the GPU; with WAIT_FOR_GPU until it is done
    const val PICTURE = 8 // for the session replays
    const val ASKED = 9 // bits: 1 effects, 2 Compose, 4 the host, 8 drawn; from 256 on TvExperiment's
    const val BLOCKS = 10 // how many effects and coroutines
    const val COLLECTIONS = 11 // since the start: 1000000 * second + 1000 * first + zeroth generation, each modulo 1000
    const val PAUSES = 12 // for garbage collections since the start, in 100 ns
    const val ALLOCATED = 13 // by this thread since the start
    const val FIELDS = 14
    private const val ROWS = 12_000

    private val rows = LongArray(ROWS * FIELDS)
    private val now = LongArray(FIELDS)

    @Volatile
    private var count = 0

    @Volatile
    private var switches = 0
    private var blocks = 0

    /** The last frame's row, or -1, its start, and what ran since it ended that isn't part of it. */
    private var lastFrame = -1
    private var aside = 0L

    val waitsForGpu: Boolean get() = switches and WAIT_FOR_GPU != 0
    val takesPictures: Boolean get() = switches and NO_PICTURES == 0

    fun set(new: Int) {
        if (new and RECORD != 0 && switches and RECORD == 0) {
            count = 0
            lastFrame = -1
        }
        switches = new
        TvExperiment.switches = new
    }

    fun begin() {
        for (i in 0 until FIELDS) now[i] = 0L
        blocks = 0
        now[START] = Stopwatch.GetTimestamp()
    }

    fun mark(part: Int) {
        now[part] = Stopwatch.GetTimestamp()
    }

    fun block() {
        blocks++
    }

    fun asked(effects: Boolean, compose: Boolean, host: Boolean) {
        now[ASKED] = (if (effects) 1L else 0L) or (if (compose) 2L else 0L) or (if (host) 4L else 0L)
    }

    fun end(drawn: Boolean) {
        val marks = TvExperiment.takeMarks()
        // A call that found nothing to do.
        if (!drawn && now[ASKED] == 0L) return
        now[KIND] = 1L
        now[ASKED] = now[ASKED] or (if (drawn) 8L else 0L) or (marks.toLong() * 256L)
        now[BLOCKS] = blocks.toLong()
        if (!drawn) now[SUBMIT] = Stopwatch.GetTimestamp()
        now[PICTURE] = now[SUBMIT]
        lastFrame = if (write()) count - 1 else -1
        aside = 0L
    }

    /** After [end], when the picture for the replays is done. */
    fun picture() {
        if (switches and RECORD == 0 || lastFrame < 0) return
        rows[lastFrame * FIELDS + PICTURE] = Stopwatch.GetTimestamp() - aside
        lastFrame = -1
    }

    fun prefetched(start: Long, done: Int, left: Int) {
        val end = Stopwatch.GetTimestamp()
        aside += end - start
        for (i in 0 until FIELDS) now[i] = 0L
        now[KIND] = 3L
        now[START] = start
        now[WORK] = end
        now[ASKED] = done.toLong()
        now[BLOCKS] = left.toLong()
        write()
    }

    fun key(number: Int, action: Int, start: Long) {
        for (i in 0 until FIELDS) now[i] = 0L
        now[KIND] = 2L
        now[START] = start
        now[WORK] = Stopwatch.GetTimestamp()
        now[ASKED] = number.toLong() * 10L + action.toLong()
        write()
    }

    private fun write(): Boolean {
        val at = count
        if (switches and RECORD == 0 || at >= ROWS) return false
        now[COLLECTIONS] = (GC.CollectionCount(2) % 1000).toLong() * 1_000_000L + (GC.CollectionCount(1) % 1000).toLong() * 1_000L + (GC.CollectionCount(0) % 1000).toLong()
        now[PAUSES] = GC.GetTotalPauseDuration().Ticks
        now[ALLOCATED] = GC.GetAllocatedBytesForCurrentThread()
        for (i in 0 until FIELDS) rows[at * FIELDS + i] = now[i]
        count = at + 1
        return true
    }

    /** All since [set] switched it on. */
    fun read(): LongArray = rows.copyOf(count * FIELDS)
}

fun traceSet(switches: Int) = FrameTrace.set(switches)

fun traceRead(): LongArray = FrameTrace.read()

fun traceTakesPictures(): Boolean = FrameTrace.takesPictures

fun tracePictureDone() = FrameTrace.picture()
