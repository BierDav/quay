package io.github.bierdav.quay

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.media3.common.VideoSize
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class VideoZoom(val label: String) {
    FIT("Fit"),
    WIDTH("Fill width"),
    HEIGHT("Fill height"),
    SCREEN("Fill screen"),
    ;

    fun scale(viewport: IntSize, video: VideoSize): Float {
        if (viewport.width <= 0 || viewport.height <= 0) return 1f
        if (video.width <= 0 || video.height <= 0 || video.pixelWidthHeightRatio <= 0f) return 1f
        val aspect = video.width * video.pixelWidthHeightRatio / video.height
        val fitWidth = minOf(viewport.width.toFloat(), viewport.height * aspect)
        val fitHeight = fitWidth / aspect
        val widthScale = viewport.width / fitWidth
        val heightScale = viewport.height / fitHeight
        return when (this) {
            FIT -> 1f
            WIDTH -> widthScale
            HEIGHT -> heightScale
            SCREEN -> maxOf(widthScale, heightScale)
        }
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
    private val maxVolume get() = audio.getStreamMaxVolume(stream).coerceAtLeast(1)

    fun current(level: PlayerLevel): Float = when (level) {
        PlayerLevel.BRIGHTNESS -> activity.window.attributes.screenBrightness.takeIf { it >= 0f }
            ?: Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f

        PlayerLevel.VOLUME -> audio.getStreamVolume(stream).toFloat() / maxVolume
    }

    fun adjust(level: PlayerLevel, by: Float): LevelFeedback = set(level, current(level) + by)

    fun set(level: PlayerLevel, fraction: Float): LevelFeedback {
        when (level) {
            PlayerLevel.BRIGHTNESS -> {
                activity.window.attributes = activity.window.attributes.apply {
                    screenBrightness = fraction.coerceIn(0.02f, 1f)
                }
            }

            PlayerLevel.VOLUME -> {
                val volume = (fraction.coerceIn(0f, 1f) * maxVolume).roundToInt()
                if (audio.getStreamVolume(stream) != volume) runCatching { audio.setStreamVolume(stream, volume, 0) }
            }
        }
        return LevelFeedback(level, current(level))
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
                        report.value(levels.adjust(level, .1f))
                        true
                    },
                    CustomAccessibilityAction("Decrease " + level.label.lowercase()) {
                        report.value(levels.adjust(level, -.1f))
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
            detectTapGestures(
                onTap = { tap.value() },
                onDoubleTap = { seek.value(if (it.x < size.width / 2f) -10_000 else 10_000) },
            )
        }.pointerInput(levels) {
            awaitEachGesture {
                trackLevelGesture(levels) { report.value(it) }
            }
        },
    )
}

private suspend fun AwaitPointerEventScope.trackLevelGesture(levels: PlayerLevels, feedback: (LevelFeedback) -> Unit) {
    val down = awaitFirstDown(requireUnconsumed = false)
    val lane = levelLane(down.position.x, size.width) ?: return
    var levelStart: Float? = null
    var event: PointerEvent
    do {
        event = awaitPointerEvent()
        val finger = event.changes.singleOrNull() ?: return
        if (finger.id != down.id) return
        val offset = finger.position - down.position
        if (finger.pressed && (levelStart != null || offset.isVerticalDrag(viewConfiguration.touchSlop))) {
            val start = levelStart ?: levels.current(lane).also { levelStart = it }
            finger.consume()
            feedback(levels.set(lane, start - offset.y / (size.height.coerceAtLeast(1) * 0.7f)))
        }
    } while (event.changes.any(PointerInputChange::pressed))
}

@Composable
internal fun Modifier.playerPinch(enabled: Boolean, onZoom: (VideoZoom) -> Unit): Modifier {
    val zoom = rememberUpdatedState(onZoom)
    return pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var pinch: PlayerPinch? = null
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val fingers = event.changes.filter { it.pressed }
                if (fingers.size >= 2) {
                    val current = pinch ?: PlayerPinch(fingers[1].position - fingers[0].position).also { pinch = it }
                    current.update(event.calculateZoom())?.let { zoom.value(it) }
                }
                if (pinch != null) event.changes.forEach { it.consume() }
            } while (fingers.isNotEmpty())
        }
    }
}

internal fun levelLane(x: Float, width: Int): PlayerLevel? = when {
    x < width * .24f -> PlayerLevel.BRIGHTNESS
    x > width * .76f -> PlayerLevel.VOLUME
    else -> null
}

private fun Offset.isVerticalDrag(slop: Float): Boolean = abs(y) > slop && abs(y) > abs(x)

private class PlayerPinch(private val span: Offset) {
    private var scale = 1f
    private var acted = false

    fun update(factor: Float): VideoZoom? {
        if (acted) return null
        scale *= factor
        val mode = when {
            scale < .84f -> VideoZoom.FIT
            scale <= 1.18f -> null
            abs(span.x) > abs(span.y) * 1.55f -> VideoZoom.WIDTH
            abs(span.y) > abs(span.x) * 1.55f -> VideoZoom.HEIGHT
            else -> VideoZoom.SCREEN
        }
        acted = mode != null
        return mode
    }
}
