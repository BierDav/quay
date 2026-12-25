package quay.tizen.scene

import System.Diagnostics.Stopwatch
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.PlatformPrefetchRequest
import androidx.compose.ui.platform.PlatformPrefetchRequestScope
import androidx.compose.ui.platform.PlatformPrefetchScheduler
import quay.ui.shared.tv.TvExperiment

/**
 * An experiment (TvExperiment.PREFETCH): lets the lists compose and lay out their next rows and cards in the time that frames leave.
 * Without the switch it forgets what they ask for, as the host does today, so they do it all when a key scrolls. Only in builds for
 * measuring (patch.py). On the GL thread.
 */
@OptIn(InternalComposeUiApi::class)
object TracePrefetch : PlatformPrefetchScheduler, PlatformPrefetchRequestScope {
    private const val FRAME_NS = 16_000_000L

    /** After a frame that took long: else a long run of them would leave no time at all. */
    private const val AT_LEAST_NS = 3_000_000L
    private const val NOTHING_NS = 500_000L
    private val urgent = ArrayDeque<PlatformPrefetchRequest>()
    private val others = ArrayDeque<PlatformPrefetchRequest>()
    private var deadline = 0L

    /** How many frames in a row the first request found the time too short and did nothing. It gets twice as much each time: else it waits forever, and all behind it. */
    private var refused = 0

    /** Makes this thread Compose's while the work runs. */
    private var turn: (() -> Unit) -> Unit = { it() }

    /** For a new scene. */
    fun begin(turn: (() -> Unit) -> Unit) {
        urgent.clear()
        others.clear()
        refused = 0
        this.turn = turn
    }

    override fun scheduleHighPriorityPrefetch(request: PlatformPrefetchRequest) {
        if (TvExperiment.has(TvExperiment.PREFETCH)) urgent.addLast(request)
    }

    override fun scheduleLowPriorityPrefetch(request: PlatformPrefetchRequest) {
        if (TvExperiment.has(TvExperiment.PREFETCH)) others.addLast(request)
    }

    override fun availableTimeNanos(): Long = maxOf(0L, deadline - Stopwatch.GetTimestamp())

    /** After each call for a frame, with when that began. */
    fun run(frame: Long) {
        if (urgent.isEmpty() && others.isEmpty()) return
        val start = Stopwatch.GetTimestamp()
        deadline = if (refused == 0) maxOf(frame + FRAME_NS, start + AT_LEAST_NS) else start + (FRAME_NS shl minOf(refused, 5))
        var done = 0
        turn {
            while (availableTimeNanos() > 0L) {
                val queue = if (urgent.isNotEmpty()) urgent else others
                val request = queue.firstOrNull() ?: break
                val begun = Stopwatch.GetTimestamp()
                val more = execute(request)
                refused = if (more && Stopwatch.GetTimestamp() - begun < NOTHING_NS) refused + 1 else 0
                if (more) break // the rest in the next frame
                queue.removeFirst()
                done++
            }
        }
        FrameTrace.prefetched(start, done, urgent.size + others.size)
    }

    private fun execute(request: PlatformPrefetchRequest): Boolean {
        val scope: PlatformPrefetchRequestScope = this
        return with(request) { scope.execute() }
    }
}
