package quay.desktop.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.window.tao.TaoWindow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import quay.desktop.MacNative
import quay.ui.player.FullscreenTransition
import quay.ui.player.PlayerWindow
import quay.ui.player.PointerActivity
import quay.ui.player.TrafficLightDiameter
import quay.ui.player.TrafficLightMetrics

/** [PlayerWindow] over a Nucleus window, which only exists once the window content composes. */
internal class TaoPlayerWindow : PlayerWindow {
    private var window: () -> TaoWindow? = { null }
    private var titleBarOverride by mutableStateOf<DpSize?>(null)
    private val activity = MutableSharedFlow<PointerActivity>(extraBufferCapacity = 4)
    private var lastPointer: Offset? = null
    private var pointerOutside = false
    private var stripWindow: Long? = null

    /** Where the traffic lights sit while nothing places them: the close button's center, left and top. */
    private var restingButtons: Pair<Dp, Dp>? = null
    private var placingButtons = false

    /** Height of the title bar Nucleus centers the traffic lights in. */
    val titleBarHeight: Dp get() = titleBarOverride?.height ?: DEFAULT_TITLE_BAR_HEIGHT

    /** Width of the title bar's drag area in the top-left corner. */
    val titleBarWidth: Dp get() = titleBarOverride?.width ?: DEFAULT_TITLE_BAR_WIDTH

    override val pointer: Flow<PointerActivity> = activity

    override val hasTrafficLights: Boolean get() = true

    override val movable: Boolean get() = true

    override val animatesFullscreen: Boolean get() = true

    override val fullscreenTransitions: Flow<FullscreenTransition> = callbackFlow {
        val handle = nsWindow()
        if (handle != null) {
            MacPlayerWindow.watchFullscreen(handle) { entering, finished ->
                trySend(FullscreenTransition(entering, finished))
            }
        }
        awaitClose { handle?.let(MacPlayerWindow::unwatchFullscreen) }
    }

    override val isFullscreen: Boolean
        get() = window()?.isFullscreen == true

    fun attach(window: () -> TaoWindow?) {
        this.window = window
        dropFullscreenPrepare()
        // Fullscreen uses macOS's own title-bar strip for the traffic lights, in the player and out of it.
        val handle = nsWindow() ?: return
        if (handle != stripWindow) {
            stripWindow = handle
            MacPlayerWindow.installFullscreenStrip(handle)
        }
    }

    fun pointerMoved(position: Offset) {
        if (position == lastPointer) return
        lastPointer = position
        pointerOutside = false
        activity.tryEmit(PointerActivity.MOVED)
    }

    /** The pointer moved to [position] in a window of [size]: outside it, it left. */
    fun pointerAt(position: Offset, size: IntSize) {
        // A key window still hears the mouse move once it has left; that's no move over the player.
        val inside = position.x >= 0 && position.y >= 0 && position.x < size.width && position.y < size.height
        if (inside) pointerMoved(position) else pointerLeft()
    }

    fun pointerLeft() {
        if (pointerOutside) return
        pointerOutside = true
        lastPointer = null
        activity.tryEmit(PointerActivity.LEFT)
    }

    override fun setFullscreen(fullscreen: Boolean) {
        window()?.setFullscreen(fullscreen)
    }

    override fun startDrag() {
        window()?.dragWindow()
    }

    override fun setTitleBar(size: DpSize?) {
        titleBarOverride = size
    }

    /**
     * Keeps the traffic lights centered over the window's leading [width] (the navigation rail), as far
     * from the top as from the sides, except while the player places them.
     */
    fun restButtonsCentered(width: Dp) {
        val metrics = trafficLightMetrics() ?: TrafficLightMetrics.Default
        val margin = (width - metrics.spacing * 2 - TrafficLightDiameter) / 2
        val resting = (margin + TrafficLightDiameter / 2).let { it to it }
        if (resting == restingButtons) return
        restingButtons = resting
        if (!placingButtons) applyButtons(resting.first, resting.second, 1f)
    }

    override fun placeButtons(firstCenter: Dp, centerFromTop: Dp, alpha: Float) {
        placingButtons = true
        applyButtons(firstCenter, centerFromTop, alpha)
    }

    private fun applyButtons(firstCenter: Dp, centerFromTop: Dp, alpha: Float) {
        nsWindow()?.let {
            MacPlayerWindow.placeButtons(
                it,
                firstCenter.value.toDouble(),
                centerFromTop.value.toDouble(),
                alpha.toDouble(),
            )
        }
    }

    override fun trafficLightMetrics(): TrafficLightMetrics? {
        val values = nsWindow()?.let { MacPlayerWindow.buttonMetrics(it) } ?: return null
        return TrafficLightMetrics(values[0].toFloat().dp, values[1].toFloat().dp, values[2].toFloat().dp)
    }

    override fun releaseButtons() {
        placingButtons = false
        val resting = restingButtons
        if (resting != null) {
            applyButtons(resting.first, resting.second, 1f)
        } else {
            nsWindow()?.let { MacPlayerWindow.releaseButtons(it) }
        }
    }

    override fun hideCursorUntilMouseMoves() {
        if (MacNative.loaded) MacPlayerWindow.hideCursorUntilMouseMoves()
    }

    override fun holdCursorHidden(hold: Boolean) {
        if (MacNative.loaded) MacPlayerWindow.holdCursorHidden(hold)
    }

    override fun enterMovieMode(aspectRatio: Float) {
        nsWindow()?.let { MacPlayerWindow.enterMovieMode(it, aspectRatio.toDouble()) }
    }

    override fun exitMovieMode() {
        nsWindow()?.let { MacPlayerWindow.exitMovieMode(it) }
    }

    internal fun nsWindow(): Long? = window()?.nsWindowHandle?.takeIf { MacNative.loaded }

    private companion object {
        val DEFAULT_TITLE_BAR_HEIGHT = 48.dp
        val DEFAULT_TITLE_BAR_WIDTH = 92.dp
    }
}

/** JNI half of `src/main/macos/PlayerWindow.m`. */
internal object MacPlayerWindow {
    external fun enterMovieMode(window: Long, aspect: Double)

    external fun exitMovieMode(window: Long)

    external fun placeButtons(window: Long, firstCenter: Double, centerFromTop: Double, alpha: Double)

    external fun buttonMetrics(window: Long): DoubleArray?

    external fun releaseButtons(window: Long)

    external fun hideCursorUntilMouseMoves()

    external fun holdCursorHidden(hold: Boolean)

    /** Shows the window's own title bar, lights included, in the strip macOS slides in while fullscreen. */
    external fun installFullscreenStrip(window: Long)

    fun interface FullscreenListener {
        fun onTransition(entering: Boolean, finished: Boolean)
    }

    external fun watchFullscreen(window: Long, listener: FullscreenListener)

    external fun unwatchFullscreen(window: Long)
}

/**
 * Nucleus lays Compose out at the fullscreen size just before a transition starts, so macOS's snapshot
 * animation morphs into the final layout. Quay animates the window live instead (see PlayerWindow.m),
 * where that shows as one frame of the whole UI at the wrong scale, so it drops Nucleus's hook.
 */
private fun dropFullscreenPrepare() {
    runCatching {
        val prepares = Class.forName("dev.nucleusframework.window.tao.ffi.NativeMetalBridge")
            .getDeclaredField("fullscreenPrepares")
            .apply { isAccessible = true }
            .get(null) as MutableMap<*, *>
        prepares.clear()
    }
}
