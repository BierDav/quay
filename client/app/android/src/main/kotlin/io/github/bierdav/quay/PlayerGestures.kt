package io.github.bierdav.quay

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.media3.common.VideoSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.roundToInt

internal enum class VideoZoom(val label: String) {
    FIT("Fit"),
    WIDTH("Fill width"),
    HEIGHT("Fill height"),
    SCREEN("Fill screen"),
    ;

    fun scale(viewport: IntSize, video: VideoSize, insets: VideoDisplayInsets = VideoDisplayInsets.Zero): Float {
        if (viewport.width <= 0 || viewport.height <= 0) return 1f
        if (video.width <= 0 || video.height <= 0 || video.pixelWidthHeightRatio <= 0f) return 1f
        val aspect = video.width * video.pixelWidthHeightRatio / video.height
        val fitWidth = minOf(viewport.width.toFloat(), viewport.height * aspect)
        val fitHeight = fitWidth / aspect
        val safeWidth = (viewport.width - insets.left - insets.right).coerceAtLeast(1f)
        val safeHeight = (viewport.height - insets.top - insets.bottom).coerceAtLeast(1f)
        val widthScale = safeWidth / fitWidth
        val heightScale = viewport.height / fitHeight
        return when (this) {
            FIT -> minOf(safeWidth / fitWidth, safeHeight / fitHeight).coerceAtMost(1f)
            WIDTH -> widthScale
            HEIGHT -> heightScale
            SCREEN -> maxOf(viewport.width / fitWidth, viewport.height / fitHeight)
        }
    }

    fun translationX(insets: VideoDisplayInsets): Float = when (this) {
        WIDTH -> (insets.left - insets.right) / 2f
        FIT, HEIGHT, SCREEN -> 0f
    }
}

internal enum class PlayerLevel(val label: String) {
    BRIGHTNESS("Brightness"),
    VOLUME("Volume"),
}

internal data class LevelFeedback(val level: PlayerLevel, val fraction: Float)

internal class PlayerLevels(private val activity: Activity) {
    private val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val stream = AudioManager.STREAM_MUSIC
    private val maxVolume = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
    private val volumeChanges = Channel<Int>(Channel.CONFLATED)

    suspend fun applyVolumeChanges() = withContext(Dispatchers.IO) {
        for (volume in volumeChanges) {
            if (audio.getStreamVolume(stream) != volume) {
                runCatching { audio.setStreamVolume(stream, volume, 0) }
            }
        }
    }

    fun current(level: PlayerLevel): Float = when (level) {
        PlayerLevel.BRIGHTNESS -> activity.window.attributes.screenBrightness.takeIf { it >= 0f }
            ?: Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f

        PlayerLevel.VOLUME -> audio.getStreamVolume(stream).toFloat() / maxVolume
    }

    fun adjust(level: PlayerLevel, by: Float): LevelFeedback = set(level, current(level) + by)

    fun set(level: PlayerLevel, fraction: Float): LevelFeedback {
        val requested = fraction.coerceIn(0f, 1f)
        when (level) {
            PlayerLevel.BRIGHTNESS -> {
                val brightness = requested.coerceAtLeast(.02f)
                val attributes = activity.window.attributes
                if (attributes.screenBrightness != brightness) {
                    attributes.screenBrightness = brightness
                    activity.window.attributes = attributes
                }
            }

            PlayerLevel.VOLUME -> volumeChanges.trySend((requested * maxVolume).roundToInt())
        }
        return LevelFeedback(level, requested)
    }
}

@Composable
internal fun PlayerGestures(
    levels: PlayerLevels,
    toggleControls: () -> Unit,
    seekBy: (Long) -> Unit,
    feedback: (LevelFeedback?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tap = rememberUpdatedState(toggleControls)
    val seek = rememberUpdatedState(seekBy)
    val report = rememberUpdatedState(feedback)
    val haptics = rememberLevelHaptics()
    Box(
        modifier.semantics {
            contentDescription = "Video"
            onClick("Show or hide player controls") {
                tap.value()
                true
            }
            customActions = PlayerLevel.entries.flatMap { level ->
                listOf(
                    CustomAccessibilityAction("Increase " + level.label.lowercase()) {
                        levels.adjust(level, .1f)
                        true
                    },
                    CustomAccessibilityAction("Decrease " + level.label.lowercase()) {
                        levels.adjust(level, -.1f)
                        true
                    },
                )
            } + listOf(
                CustomAccessibilityAction("Back 10 seconds") {
                    seek.value(-10_000)
                    true
                },
                CustomAccessibilityAction("Forward 10 seconds") {
                    seek.value(10_000)
                    true
                },
            )
        }.pointerInput(Unit) {
            coroutineScope {
                var previous: VideoTap? = null
                var pendingSingleTap: Job? = null
                val doubleTapDistance = 72.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val up = awaitVideoTap(down)
                    if (up == null) {
                        previous = null
                    } else {
                        val current = VideoTap(up.position, up.uptimeMillis)
                        val first = previous
                        val right = current.position.x >= size.width / 2f
                        val doubleTap = first != null &&
                            current.at - first.at <= viewConfiguration.doubleTapTimeoutMillis &&
                            (first.position.x >= size.width / 2f) == right &&
                            (current.position - first.position).getDistance() <= doubleTapDistance
                        if (doubleTap) {
                            pendingSingleTap?.cancel()
                            pendingSingleTap = null
                            previous = null
                            seek.value(if (right) 10_000 else -10_000)
                        } else {
                            previous = current
                            pendingSingleTap?.cancel()
                            pendingSingleTap = launch {
                                delay(viewConfiguration.doubleTapTimeoutMillis)
                                previous = null
                                tap.value()
                            }
                        }
                    }
                }
            }
        }.pointerInput(levels, haptics) {
            awaitEachGesture {
                trackLevelGesture(levels, haptics) { report.value(it) }
            }
        },
    )
}

private data class VideoTap(val position: Offset, val at: Long)

private suspend fun AwaitPointerEventScope.awaitVideoTap(down: PointerInputChange): PointerInputChange? {
    val deadline = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
    while (true) {
        val change = awaitPointerEvent().changes.singleOrNull()
            ?.takeIf { it.id == down.id && !it.isConsumed && it.uptimeMillis < deadline } ?: return null
        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) return null
        if (change.changedToUp()) {
            change.consume()
            return change
        }
        if (awaitPointerEvent(PointerEventPass.Final).changes.any(PointerInputChange::isConsumed)) return null
    }
}

private suspend fun AwaitPointerEventScope.trackLevelGesture(
    levels: PlayerLevels,
    haptics: LevelHaptics,
    feedback: (LevelFeedback?) -> Unit,
) {
    val down = awaitFirstDown(requireUnconsumed = false)
    val lane = levelLane(down.position.x, size.width) ?: return
    val ticks = haptics.gesture()
    val velocity = VelocityTracker()
    velocity.addPosition(down.uptimeMillis, down.position)
    var levelStart: Float? = null
    var event: PointerEvent
    try {
        do {
            event = awaitPointerEvent()
            val finger = event.changes.singleOrNull() ?: return
            if (finger.id != down.id || finger.isConsumed) return
            velocity.addPosition(finger.uptimeMillis, finger.position)
            val offset = finger.position - down.position
            if (finger.pressed && (levelStart != null || offset.isVerticalDrag(viewConfiguration.touchSlop))) {
                val start = levelStart ?: levels.current(lane).also { levelStart = it }
                finger.consume()
                val level = levels.set(lane, start - offset.y / (size.height.coerceAtLeast(1) * 0.7f))
                feedback(level)
                ticks.update(level.fraction, velocity.calculateVelocity().y)
            }
        } while (event.changes.any(PointerInputChange::pressed))
    } finally {
        if (levelStart != null) feedback(null)
    }
}

@Composable
internal fun Modifier.playerPinch(
    enabled: Boolean,
    selectedZoom: VideoZoom,
    modeScales: List<Pair<VideoZoom, Float>>,
    onPreview: (Float) -> Unit,
    onRelease: (VideoZoom?) -> Unit,
): Modifier {
    val preview = rememberUpdatedState(onPreview)
    val release = rememberUpdatedState(onRelease)
    val selected = rememberUpdatedState(selectedZoom)
    val scales = rememberUpdatedState(modeScales)
    val haptics = LocalHapticFeedback.current
    return pointerInput(enabled, haptics) {
        if (!enabled) return@pointerInput
        var pinch: PlayerPinch? = null
        try {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val initialMode = selected.value
                val (initialScale, minScale, maxScale) = zoomBounds(initialMode, scales.value)
                var previousMode = initialMode
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val fingers = event.changes.filter { it.pressed }
                    if (fingers.size >= 2) {
                        val current = pinch ?: PlayerPinch().also { pinch = it }
                        current.update(event.calculateZoom())
                        val liveScale = elasticVideoScale(initialScale, current.delta, minScale, maxScale)
                        preview.value(liveScale)
                        val mode = nearestZoomMode(liveScale, scales.value) ?: initialMode
                        if (mode != previousMode) {
                            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            previousMode = mode
                        }
                    }
                    if (pinch != null) event.changes.forEach { it.consume() }
                } while (fingers.isNotEmpty())
                pinch?.let {
                    val liveScale = elasticVideoScale(initialScale, it.delta, minScale, maxScale)
                    release.value(nearestZoomMode(liveScale, scales.value))
                }
                pinch = null
            }
        } finally {
            if (pinch != null) release.value(null)
        }
    }
}

internal fun levelLane(x: Float, width: Int): PlayerLevel? = when {
    x < width * .24f -> PlayerLevel.BRIGHTNESS
    x > width * .76f -> PlayerLevel.VOLUME
    else -> null
}

private fun Offset.isVerticalDrag(slop: Float): Boolean = abs(y) > slop && abs(y) > abs(x)

private class PlayerPinch {
    var delta = 0f
        private set

    fun update(change: Float) {
        if (change.isFinite() && change > 0f) delta += ln(change)
    }
}

private fun zoomBounds(initial: VideoZoom, modeScales: List<Pair<VideoZoom, Float>>): Triple<Float, Float, Float> =
    Triple(
        modeScales.firstOrNull { it.first == initial }?.second ?: 1f,
        modeScales.minOfOrNull { it.second } ?: 1f,
        modeScales.maxOfOrNull { it.second } ?: 1f,
    )

private fun nearestZoomMode(liveScale: Float, modeScales: List<Pair<VideoZoom, Float>>): VideoZoom? =
    modeScales.minByOrNull { abs(ln(it.second.coerceAtLeast(0.01f)) - ln(liveScale.coerceAtLeast(0.01f))) }?.first

internal fun elasticVideoScale(initialScale: Float, delta: Float, minScale: Float, maxScale: Float): Float {
    val start = ln(initialScale.coerceAtLeast(0.01f))
    val desired = start + delta * .65f
    val lower = minOf(ln(minScale.coerceAtLeast(0.01f)), start)
    val upper = maxOf(ln(maxScale.coerceAtLeast(0.01f)), start)
    val overshoot = .18f
    val resisted = when {
        desired < lower -> lower - overshoot * ln1p((lower - desired) / overshoot)
        desired > upper -> upper + overshoot * ln1p((desired - upper) / overshoot)
        else -> desired
    }
    return exp(resisted)
}
