/*
 * Copyright 2023 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// Changed for Quay: cut from Surface.kt, SurfaceImpl.kt, SurfaceDefaults.kt and SurfaceStyles.kt of tv-material 1.1.0. Only the Surface
// that nothing can press is here, without its border and glow, which need Android and which it doesn't have by default.
package androidx.tv.material3

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The [Surface] is a building block component that will be used for any element on TV such as
 * buttons, cards, navigation, or a simple background etc. This non-interactive Surface is similar
 * to Compose Material's Surface composable
 *
 * @param modifier Modifier to be applied to the layout corresponding to the surface
 * @param tonalElevation When [colors] is [ColorScheme.surface], a higher the elevation will result
 *   in a darker color in light theme and lighter color in dark theme.
 * @param shape Defines the surface's shape.
 * @param colors Defines the background & content color to be used in this Surface. See
 *   [SurfaceDefaults.colors].
 * @param content defines the [Composable] content inside the surface
 */
@NonRestartableComposable
@Composable
fun Surface(
    modifier: Modifier = Modifier,
    tonalElevation: Dp = 0.dp,
    shape: Shape = SurfaceDefaults.shape,
    colors: SurfaceColors = SurfaceDefaults.colors(),
    content: @Composable (BoxScope.() -> Unit),
) {
    val absoluteElevation = LocalAbsoluteTonalElevation.current + tonalElevation

    CompositionLocalProvider(
        LocalContentColor provides colors.contentColor,
        LocalAbsoluteTonalElevation provides absoluteElevation,
    ) {
        val backgroundColorByState =
            calculateSurfaceColorAtElevation(
                color = colors.containerColor,
                elevation = LocalAbsoluteTonalElevation.current,
            )

        Box(
            modifier = modifier.background(backgroundColorByState, shape).clip(shape),
            propagateMinConstraints = true,
            content = content,
        )
    }
}

/** Contains the default values used by a non-interactive [Surface] */
object SurfaceDefaults {
    /** Represents the default shape used by a non-interactive [Surface] */
    val shape: Shape
        @ReadOnlyComposable @Composable get() = RectangleShape

    /**
     * Creates a [SurfaceColors] that represents the default container & content colors used by a
     * non-interactive [Surface].
     *
     * @param containerColor the container color of this Surface
     * @param contentColor the content color of this Surface
     */
    @ReadOnlyComposable
    @Composable
    fun colors(
        containerColor: Color = MaterialTheme.colorScheme.surface,
        contentColor: Color = contentColorFor(containerColor),
    ) = SurfaceColors(containerColor = containerColor, contentColor = contentColor)
}

/** Contains the default colors used by a non-interactive [Surface] */
@Immutable
class SurfaceColors internal constructor(internal val containerColor: Color, internal val contentColor: Color) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SurfaceColors) return false

        if (containerColor != other.containerColor) return false
        if (contentColor != other.contentColor) return false

        return true
    }

    override fun hashCode(): Int {
        var result = containerColor.hashCode()
        result = 31 * result + contentColor.hashCode()

        return result
    }

    override fun toString(): String {
        return "SurfaceColors(containerColor=$containerColor, contentColor=$contentColor)"
    }
}

@Composable
internal fun calculateSurfaceColorAtElevation(color: Color, elevation: Dp): Color {
    return if (color == MaterialTheme.colorScheme.surface) {
        MaterialTheme.colorScheme.surfaceColorAtElevation(elevation)
    } else {
        color
    }
}

/**
 * CompositionLocal containing the current absolute elevation provided by Surface components. This
 * absolute elevation is a sum of all the previous elevations. Absolute elevation is only used for
 * calculating surface tonal colors.
 */
internal val LocalAbsoluteTonalElevation = compositionLocalOf { 0.dp }
