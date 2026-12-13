package io.github.bierdav.quay

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlin.math.abs
import kotlin.math.pow

@Composable
internal fun rememberLevelHaptics(): LevelHaptics {
    val context = LocalContext.current
    val fallback = LocalHapticFeedback.current
    return remember(context, fallback) { LevelHaptics(context, fallback) }
}

internal class LevelHaptics(private val context: Context, private val fallback: HapticFeedback) {
    private val vibrator = if (Build.VERSION.SDK_INT >= 33) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator?.takeIf {
            it.areAllPrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                VibrationEffect.Composition.PRIMITIVE_CLICK,
            )
        }
    } else {
        null
    }

    fun gesture() = Gesture(
        vibrator?.takeIf {
            Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0
        },
    )

    inner class Gesture(private val motor: Vibrator?) {
        private var position: Float? = null
        private var lastPulse = 0L
        private var endpoint: Float? = null
        private val interval = if (Build.VERSION.SDK_INT >= 33 && motor != null) {
            (motor.getPrimitiveDurations(VibrationEffect.Composition.PRIMITIVE_LOW_TICK).first() * 5).coerceAtLeast(25)
        } else {
            35
        }

        fun update(fraction: Float, velocity: Float) {
            val now = SystemClock.uptimeMillis()
            val speed = (abs(velocity) / 2_000f).coerceIn(0f, 1f).pow(2)
            val edge = fraction.takeIf { it == 0f || it == 1f }
            val previous = position
            if (edge != null) {
                if (endpoint != edge) {
                    pulse((.05f + .95f * speed).pow(1f / .89f), edge = true)
                    lastPulse = now
                }
                position = fraction
            } else if (previous == null || (abs(fraction - previous) >= .015f && now - lastPulse >= interval)) {
                pulse((.2f * fraction * fraction + .15f * speed).pow(1f / .89f), edge = false)
                position = fraction
                lastPulse = now
            }
            endpoint = edge
        }

        private fun pulse(strength: Float, edge: Boolean) {
            if (Build.VERSION.SDK_INT >= 33 && motor != null) {
                val composition = VibrationEffect.startComposition()
                val primitive = if (edge) {
                    VibrationEffect.Composition.PRIMITIVE_CLICK
                } else {
                    VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                }
                repeat(if (edge) 1 else 5) { composition.addPrimitive(primitive, strength) }
                motor.vibrate(
                    composition.compose(),
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH),
                )
            } else {
                val tick = if (edge) {
                    HapticFeedbackType.GestureThresholdActivate
                } else {
                    HapticFeedbackType.SegmentFrequentTick
                }
                fallback.performHapticFeedback(tick)
            }
        }
    }
}
