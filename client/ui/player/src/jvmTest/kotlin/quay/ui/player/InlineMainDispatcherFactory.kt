package quay.ui.player

import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.internal.MainDispatcherFactory
import kotlin.coroutines.CoroutineContext

/**
 * The Nucleus window runtime makes Tao's event loop Dispatchers.Main, which tests never start, so Tao would run Main
 * work on a fallback thread of its own and race the test's scene. Registered for this module's test JVMs only, this
 * factory outranks Tao's and runs Main work on the calling thread (as ui:shared's tests do).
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
