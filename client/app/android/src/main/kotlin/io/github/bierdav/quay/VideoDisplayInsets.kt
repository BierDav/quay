package io.github.bierdav.quay

import android.os.Build
import android.view.RoundedCorner
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection

/** The edges of the screen the video keeps clear of when it fits: cutouts and rounded corners, in pixels. */
internal data class VideoDisplayInsets(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    companion object {
        val Zero = VideoDisplayInsets(0f, 0f, 0f, 0f)
    }
}

@Composable
internal fun videoDisplayInsetsPx(): VideoDisplayInsets {
    val cutout = WindowInsets.displayCutout.asPaddingValues()
    val direction = LocalLayoutDirection.current
    val windowInsets = LocalView.current.rootWindowInsets
    val density = LocalDensity.current
    fun cornerRadiusPx(position: Int): Float {
        val radius = if (Build.VERSION.SDK_INT >= 31) windowInsets?.getRoundedCorner(position)?.radius else null
        return (radius ?: 0).toFloat()
    }
    return with(density) {
        val left = maxOf(
            cutout.calculateLeftPadding(direction).toPx(),
            cornerRadiusPx(RoundedCorner.POSITION_TOP_LEFT),
            cornerRadiusPx(RoundedCorner.POSITION_BOTTOM_LEFT),
        )
        val right = maxOf(
            cutout.calculateRightPadding(direction).toPx(),
            cornerRadiusPx(RoundedCorner.POSITION_TOP_RIGHT),
            cornerRadiusPx(RoundedCorner.POSITION_BOTTOM_RIGHT),
        )
        VideoDisplayInsets(
            left = left,
            top = cutout.calculateTopPadding().toPx(),
            right = right,
            bottom = cutout.calculateBottomPadding().toPx(),
        )
    }
}
