package quay.tizen

import androidx.lifecycle.ClrMainDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.setMain
import kotlin.coroutines.CoroutineContext

/**
 * Makes `Dispatchers.Main` the scene that is open, whichever that is. Each scene installs a dispatcher of its own, a new one
 * after the TV took the GL context away, say, and nothing runs any more what the closed one's gets. Paging keeps the first
 * `Dispatchers.Main` it sees for good, so the lists of a later scene would never get their rows, and Home's would go on
 * shimmering, which draws the screen all the time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun followSceneWithMain() = Dispatchers.setMain(SceneMain(now = false))

private class SceneMain(private val now: Boolean) : MainCoroutineDispatcher() {
    private val scene: MainCoroutineDispatcher
        get() {
            val main = checkNotNull(ClrMainDispatcher.dispatcher) { "No scene has been opened yet" }
            return if (now) main.immediate else main
        }

    override val immediate: MainCoroutineDispatcher get() = if (now) this else SceneMain(now = true)

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = scene.isDispatchNeeded(context)

    override fun dispatch(context: CoroutineContext, block: Runnable) = scene.dispatch(context, block)
}
