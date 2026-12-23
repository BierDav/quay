/** As much of app.cash.turbine as Quay's data tests use. */
package app.cash.turbine

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow

class TurbineTestContext<T>(private val events: Channel<T>) {
    suspend fun awaitItem(): T = withTimeout(3_000L) { events.receive() }
    fun expectNoEvents() { check(events.tryReceive().isFailure) { "Expected no events" } }
}

suspend fun <T> Flow<T>.test(validate: suspend TurbineTestContext<T>.() -> Unit) {
    val source = this
    coroutineScope {
        val events = Channel<T>(Channel.UNLIMITED)
        val job = launch(Dispatchers.Unconfined) { source.collect { events.send(it) } }
        val context = TurbineTestContext(events)
        context.validate()
        context.expectNoEvents()
        job.cancelAndJoin()
    }
}
