/** As much of kotlinx-coroutines-test, which DotKt has not, as Quay's data tests use: runTest with a clock that skips what would be waited for. */
@file:OptIn(InternalCoroutinesApi::class)

package kotlinx.coroutines.test

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.util.concurrent.synchronized
import kotlin.coroutines.CoroutineContext

private class Task(val time: Long, val run: () -> Unit)

private class TestClock : CoroutineDispatcher(), Delay {
    private val tasks = mutableListOf<Task>()
    private val came = System.Threading.AutoResetEvent(false)

    var now = 0L
        private set

    override fun dispatch(context: CoroutineContext, block: Runnable) = add(0) { block.run() }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
        add(timeMillis) { continuation.resumeWith(Result.success(Unit)) }

    private fun add(delay: Long, run: () -> Unit) {
        synchronized(this) { tasks.add(Task(now + delay, run)) }
        came.Set()
    }

    /** Runs what comes next, if there is anything [until] that time. Of two at the same time, the first that was added. */
    fun runNext(until: Long): Boolean {
        val next = synchronized(this) {
            val first = tasks.minByOrNull { it.time }?.takeIf { it.time <= until }
            if (first != null) {
                tasks.remove(first)
                now = maxOf(now, first.time)
            }
            first
        } ?: return false
        next.run()
        return true
    }

    /** For what another thread does. */
    fun await() {
        came.WaitOne(100)
    }
}

class TestScope internal constructor(scope: CoroutineScope, internal val runNext: (until: Long) -> Boolean, internal val now: () -> Long) :
    CoroutineScope {
    override val coroutineContext = scope.coroutineContext
}

val TestScope.currentTime: Long get() = now()

fun TestScope.runCurrent() {
    while (runNext(now())) Unit
}

fun TestScope.advanceUntilIdle() {
    while (runNext(Long.MAX_VALUE)) Unit
}

fun runTest(testBody: suspend TestScope.() -> Unit) {
    val clock = TestClock()
    val test = CoroutineScope(clock + Job()).async { TestScope(this, { clock.runNext(it) }, { clock.now }).testBody() }
    while (!test.isCompleted) if (!clock.runNext(Long.MAX_VALUE)) clock.await()
    runBlocking { test.await() }
}
