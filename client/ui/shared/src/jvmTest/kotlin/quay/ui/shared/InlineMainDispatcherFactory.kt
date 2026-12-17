package quay.ui.shared

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.internal.MainDispatcherFactory
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertSame

/**
 * The Nucleus window runtime (which ui:player brings in) makes Tao's event loop Dispatchers.Main. Tests never start
 * that loop, so Tao runs Main on a fallback thread of its own, and Compose's global snapshot notifications sent from
 * there race the test's scene: "Detected multithreaded access to SnapshotStateObserver". This factory, registered for
 * the test JVMs only, outranks Tao's (priority 100) and runs Main work on the calling thread, as the render tests'
 * `Dispatchers.setMain(UnconfinedTestDispatcher())` does.
 */
@OptIn(InternalCoroutinesApi::class)
class InlineMainDispatcherFactory : MainDispatcherFactory {
    override val loadPriority: Int = 200

    override fun createDispatcher(allFactories: List<MainDispatcherFactory>): MainCoroutineDispatcher = InlineMain
}

private object InlineMain : MainCoroutineDispatcher() {
    override val immediate: MainCoroutineDispatcher get() = this

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = false

    override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()

    override fun toString(): String = "InlineMain"
}

class InlineMainDispatcherTest {
    @Test
    fun `main work stays on the calling thread instead of a Tao fallback thread`() = runBlocking {
        val caller = Thread.currentThread()
        assertSame(caller, withContext(Dispatchers.Main) { Thread.currentThread() })
    }
}
