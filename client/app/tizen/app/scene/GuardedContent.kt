package quay.tizen.scene

import kotlin.concurrent.Volatile
import org.jetbrains.skia.Canvas
import tvscene.SceneHost
import tvscene.SceneKey
import tvscene.ScenePlayerState
import tvscene.SceneTextInputState
import tvscene.skia.SkiaContent

private const val LOG_ERROR = 3
private const val LOGGED_CALLS = 12

/**
 * Shows [pages], and once an error ends them [sorry] in their place: on a TV nobody reads a log. If that fails too, the errors
 * go to the host, which writes the first on the screen itself, and the keys are left to it, so that Back leaves the app.
 *
 * @param pages gets the function to call with an error that no call of the host sees, from any thread
 * @param sorry gets the error, and the function that shows [pages] again
 * @param heard gets every event of the app, whatever shows
 * @param report gets every error, on the thread it happened on
 */
class GuardedContent(
    private val host: SceneHost,
    private val pages: (failed: (Throwable) -> Unit) -> SkiaContent,
    private val sorry: (error: Throwable, again: () -> Unit) -> SkiaContent,
    private val heard: (event: Int) -> Unit = {},
    report: (Throwable) -> Unit = {},
) : SkiaContent {
    /** An error in the report itself must not reach the host in place of the error page. */
    private val report: (Throwable) -> Unit = { error ->
        try {
            report(error)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            host.log(LOG_ERROR, "quay: ${e::class.simpleName} while reporting an error")
        }
    }
    private var width = 0
    private var height = 0
    private var density = 1f

    /** What ended the pages, until [sorry] shows. */
    @Volatile
    private var failure: Throwable? = null

    @Volatile
    private var again = false
    private var apologized = false
    private var gaveUp = false

    /** So that pages which are gone can't end those that show. */
    @Volatile
    private var round = 0

    /** Null if the pages failed before there were any. */
    @Volatile
    private var shown: SkiaContent? = open()

    private fun open(): SkiaContent? {
        val mine = ++round
        return guard(null) { pages { if (round == mine) fail(it) } }
    }

    private fun fail(error: Throwable) {
        val first = failure == null
        // Before the report, which takes its time: the error page can show meanwhile.
        if (first) failure = error
        report(error)
        if (!first) return
        // Without the message, which may have an address in it.
        val calls = error.stackTraceToString().lines().map { it.trim() }.filter { it.startsWith("at ") }.take(LOGGED_CALLS)
        host.log(LOG_ERROR, "quay: stopped by ${error::class.simpleName}\n" + calls.joinToString("\n"))
    }

    /** What [block] returns; [otherwise] if it failed, and the next frame shows [sorry]. */
    private inline fun <T> guard(otherwise: T, block: () -> T): T = try {
        block()
    } catch (
        @Suppress("TooGenericExceptionCaught") e: Throwable,
    ) {
        if (apologized) {
            gaveUp = true
            report(e)
            throw e
        }
        fail(e)
        otherwise
    }

    private fun replace(next: () -> SkiaContent?) {
        round++
        try {
            shown?.dispose()
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            report(e)
            host.log(LOG_ERROR, "quay: ${e::class.simpleName} while closing what failed")
        }
        shown = null
        shown = next()
        shown?.resize(width, height, density)
    }

    override fun resize(width: Int, height: Int, density: Float) {
        this.width = width
        this.height = height
        this.density = density
        guard(Unit) { shown?.resize(width, height, density) ?: Unit }
    }

    override fun draw(canvas: Canvas, timeNanos: Long): Boolean {
        val error = failure
        if (error != null && !apologized) {
            apologized = true
            guard(Unit) { replace { sorry(error) { again = true } } }
        } else if (again) {
            again = false
            apologized = false
            failure = null
            guard(Unit) { replace { open() } }
        }
        return guard(false) { shown?.draw(canvas, timeNanos) ?: false }
    }

    /** Not for pages that have just failed: the next frame closes them. */
    override fun spareTime() {
        if (failure == null || apologized) guard(Unit) { shown?.spareTime() ?: Unit }
    }

    override fun key(event: SceneKey): Boolean = !gaveUp && guard(true) { shown?.key(event) ?: true }

    override fun playerState(state: ScenePlayerState) = guard(Unit) { shown?.playerState(state) ?: Unit }

    override fun textInput(state: SceneTextInputState) = guard(Unit) { shown?.textInput(state) ?: Unit }

    override fun appEvent(event: Int) {
        heard(event)
        guard(Unit) { shown?.appEvent(event) ?: Unit }
    }

    override fun dispose() = shown?.dispose() ?: Unit
}
