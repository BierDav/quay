package io.github.bierdav.quay

import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur

@Suppress("CompositionLocalAllowlist") // Every overlay samples the same player surface.
internal val LocalPlayerBackdrop = staticCompositionLocalOf<HazeState?> { null }

@Composable
internal fun Modifier.playerBackdrop(shape: Shape, tint: Color = playerControlBackground): Modifier {
    val source = LocalPlayerBackdrop.current
    val clipped = clip(shape)
    if (source == null) return clipped.background(tint)

    val style = remember(tint) {
        HazeBlurStyle {
            val overlay = HazeColorEffect.tint(tint)
            blurRadius(22.dp)
            noiseFactor(0f)
            backgroundColor(Color.Black)
            colorEffects(listOf(overlay))
            fallbackColorEffect(overlay)
        }
    }
    return clipped.hazeBlur(input = HazeInput.Sources(source), style = style)
}
