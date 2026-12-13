package quay.ui.shared

import androidx.compose.ui.graphics.Color
import coil3.PlatformContext

/** Loads [url] at thumbnail size and returns its dominant accent color, or null if it cannot be loaded. */
internal expect suspend fun loadArtworkAccentColor(context: PlatformContext, url: String): Color?

/**
 * Averages a 12×12 sample of the image, weighting saturated pixels higher and ignoring near-black ones,
 * so the result tracks the artwork's dominant hue rather than its letterboxing.
 */
internal fun accentColorFromPixels(width: Int, height: Int, argbAt: (x: Int, y: Int) -> Int): Color? {
    var rSum = 0L
    var gSum = 0L
    var bSum = 0L
    var weightSum = 0L
    val stepX = (width / 12).coerceAtLeast(1)
    val stepY = (height / 12).coerceAtLeast(1)
    for (y in 0 until height step stepY) {
        for (x in 0 until width step stepX) {
            val pixel = argbAt(x, y)
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val max = maxOf(r, g, b)
            if (max < 40) continue
            val chroma = max - minOf(r, g, b)
            val weight = (1 + chroma / 16).toLong()
            rSum += r * weight
            gSum += g * weight
            bSum += b * weight
            weightSum += weight
        }
    }
    if (weightSum == 0L) return null
    return Color((rSum / weightSum).toInt(), (gSum / weightSum).toInt(), (bSum / weightSum).toInt())
}
