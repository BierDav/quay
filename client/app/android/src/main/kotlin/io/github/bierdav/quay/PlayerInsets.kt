package io.github.bierdav.quay

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp

internal data class PlayerInsets(val side: Dp, val top: Dp, val bottom: Dp) {
    val padding get() = PaddingValues(start = side, end = side, top = top, bottom = bottom)
}

@Composable
internal fun symmetricPlayerInsets(insets: WindowInsets = WindowInsets.safeDrawing): PlayerInsets {
    val padding = insets.asPaddingValues()
    val direction = LocalLayoutDirection.current
    val side = maxOf(padding.calculateLeftPadding(direction), padding.calculateRightPadding(direction))
    return PlayerInsets(side, padding.calculateTopPadding(), padding.calculateBottomPadding())
}
