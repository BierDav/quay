package quay.ui.shared.screens

import androidx.compose.ui.graphics.Color
import quay.ui.shared.connect.relativeLuminance
import kotlin.math.max
import kotlin.math.min

/** A solid lettering sample and the artwork beside it, after the hero's existing fade. */
internal data class LogoEdge(val ink: Color, val backdropLuminance: Double)

/**
 * Finds the smallest change that reaches 3:1 along most of a colour group's outline. A group can cross patches
 * of very different brightness, so both directions are checked. When neither meets the target, keep the shade
 * that makes the largest share readable within the allowed adjustment.
 */
internal fun logoShade(edges: List<LogoEdge>): Float {
    if (edges.isEmpty()) return 0f
    val required = edges.size * READABLE_EDGE_SHARE
    var bestShade = 0f
    var bestCount = edges.readableCount(bestShade)
    if (bestCount >= required) return bestShade

    for (step in 1..SHADE_STEPS) {
        val amount = step * MAX_SHADE / SHADE_STEPS
        val lighter = edges.readableCount(amount)
        val darker = edges.readableCount(-amount)
        val shade = if (lighter >= darker) amount else -amount
        val count = max(lighter, darker)
        if (count >= required) return shade
        if (count > bestCount) {
            bestCount = count
            bestShade = shade
        }
    }
    return bestShade
}

private fun List<LogoEdge>.readableCount(shade: Float): Int = count { edge ->
    val face = edge.ink.shadeLogoPixel(shade).relativeLuminance()
    val backdrop = edge.backdropLuminance
    (max(face, backdrop) + 0.05) / (min(face, backdrop) + 0.05) >= MIN_EDGE_CONTRAST
}

/** Moves RGB channels toward white or black by the same fraction, preserving hue and the source alpha. */
internal fun Color.shadeLogoPixel(shade: Float): Color {
    val keep = 1f - kotlin.math.abs(shade)
    val add = shade.coerceAtLeast(0f)
    return copy(red = red * keep + add, green = green * keep + add, blue = blue * keep + add)
}

private const val MIN_EDGE_CONTRAST = 3.0
private const val READABLE_EDGE_SHARE = 0.9
private const val MAX_SHADE = 0.65f
private const val SHADE_STEPS = 32
