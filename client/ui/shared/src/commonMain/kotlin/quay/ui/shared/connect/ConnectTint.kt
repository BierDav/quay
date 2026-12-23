package quay.ui.shared.connect

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import coil3.request.ImageRequest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The colours Connect's bar takes from what plays: [container] behind the bar and its open list, [progress] filling
 * it from the left as playback advances, [sheet], the darkest, for the play button's glyph and [accent] for the
 * device line and the play button.
 *
 * Each is pinned to a relative luminance rather than a lightness, so a yellow and a blue show read the same: the
 * fills stay dark enough for Quay's light text (onSurfaceVariant still clears WCAG's 4.5:1 on [progress]) and the
 * accent stays light enough for 4.5:1 on either fill.
 */
@Immutable
data class ConnectTint(val container: Color, val progress: Color, val sheet: Color, val accent: Color) {
    /** The tile that holds a missing cover's place: lighter than either fill, and still 3:1 under an [accent] icon. */
    val tile: Color get() = lerp(progress, accent, TILE_SHARE)

    /** The shimmer that passes over the [tile] while its cover may still come. */
    val shimmer: Color get() = lerp(progress, accent, SHIMMER_SHARE)

    companion object {
        /** The tint for a show whose artwork's theme colour is [seed]. Vivid colours are calmed down. */
        fun from(seed: Color): ConnectTint {
            val (hue, saturation) = seed.hueAndSaturation()
            val calm = min(saturation, MAX_SATURATION)
            return ConnectTint(
                container = withLuminance(hue, calm, CONTAINER_LUMINANCE),
                progress = withLuminance(hue, calm, PROGRESS_LUMINANCE),
                sheet = withLuminance(hue, calm, SHEET_LUMINANCE),
                accent = withLuminance(hue, min(saturation, MAX_ACCENT_SATURATION), ACCENT_LUMINANCE),
            )
        }

        /** Quay's own neutral look, before artwork arrives or for a title without any. */
        fun neutral(container: Color, sheet: Color, accent: Color) =
            ConnectTint(container, progress = withLuminance(0f, 0f, PROGRESS_LUMINANCE), sheet, accent)

        private const val MAX_SATURATION = 0.5f
        private const val MAX_ACCENT_SATURATION = 0.6f
        private const val CONTAINER_LUMINANCE = 0.026
        private const val PROGRESS_LUMINANCE = 0.06
        private const val SHEET_LUMINANCE = 0.011
        private const val ACCENT_LUMINANCE = 0.52
        private const val TILE_SHARE = 0.2f
        private const val SHIMMER_SHARE = 0.32f
    }
}

/**
 * The theme colour of an image given as ARGB [pixels]: the most common hue among its colourful, mid-bright pixels,
 * averaged. A black-and-white image gives a neutral grey.
 */
fun themeColorOf(pixels: IntArray): Color {
    val bins = DoubleArray(HUE_BINS)
    val samples = pixels.map(::Sample)
    for (s in samples) bins[s.bin] += s.weight
    val best = bins.indices.maxBy { bins[it] }
    var r = 0.0
    var g = 0.0
    var b = 0.0
    var total = 0.0
    for (s in samples) {
        val distance = abs(s.bin - best).let { min(it, HUE_BINS - it) }
        if (distance > 1) continue
        r += s.r * s.weight
        g += s.g * s.weight
        b += s.b * s.weight
        total += s.weight
    }
    if (total <= 0.0) return Color.Gray
    return Color((r / total).toFloat(), (g / total).toFloat(), (b / total).toFloat())
}

/** One pixel: its colour, its hue's bin and how much it speaks for the image (colourful, neither black nor white). */
private class Sample(argb: Int) {
    val r = (argb shr 16 and 0xFF) / 255.0
    val g = (argb shr 8 and 0xFF) / 255.0
    val b = (argb and 0xFF) / 255.0
    val bin: Int
    val weight: Double

    init {
        val hi = max(r, max(g, b))
        val lo = min(r, min(g, b))
        val saturation = if (hi <= 0.0) 0.0 else (hi - lo) / hi
        bin = ((hueOf(r, g, b, hi, lo) / 360.0) * HUE_BINS).toInt().coerceIn(0, HUE_BINS - 1)
        // Near-black and blown-out pixels say little about the show's colour.
        val exposure = if (hi < MIN_VALUE || lo > MAX_VALUE) EXPOSURE_FLOOR else 1.0
        weight = (GREY_WEIGHT + saturation * saturation) * exposure
    }
}

/** Draws [painter] small and returns its theme colour, or null when it cannot be read (e.g. a GPU-only bitmap). */
internal fun Painter.themeColor(): Color? = runCatching {
    val bitmap = ImageBitmap(SAMPLE_WIDTH, SAMPLE_HEIGHT)
    CanvasDrawScope().draw(
        Density(1f),
        LayoutDirection.Ltr,
        Canvas(bitmap),
        Size(SAMPLE_WIDTH.toFloat(), SAMPLE_HEIGHT.toFloat()),
    ) { draw(size) }
    val map = bitmap.toPixelMap()
    val pixels = IntArray(SAMPLE_WIDTH * SAMPLE_HEIGHT) { map[it % SAMPLE_WIDTH, it / SAMPLE_WIDTH].toArgb() }
    themeColorOf(pixels)
}.getOrNull()

/** Asks Coil for an image whose pixels [themeColor] can read: on Android, not a hardware bitmap. */
internal expect fun ImageRequest.Builder.readablePixels(): ImageRequest.Builder

/** WCAG's relative luminance. */
internal fun Color.relativeLuminance(): Double {
    fun channel(v: Float): Double = if (v <= 0.04045f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    return 0.2126 * channel(red) + 0.7152 * channel(green) + 0.0722 * channel(blue)
}

/** WCAG's contrast ratio between two opaque colours. */
internal fun contrastOf(a: Color, b: Color): Double {
    val la = a.relativeLuminance()
    val lb = b.relativeLuminance()
    return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
}

private fun hueOf(r: Double, g: Double, b: Double, hi: Double, lo: Double): Double {
    val d = hi - lo
    if (d <= 0.0) return 0.0
    val h = when (hi) {
        r -> ((g - b) / d).mod(6.0)
        g -> (b - r) / d + 2
        else -> (r - g) / d + 4
    }
    return h * 60.0
}

private fun Color.hueAndSaturation(): Pair<Float, Float> {
    val hi = max(red, max(green, blue))
    val lo = min(red, min(green, blue))
    val lightness = (hi + lo) / 2
    val d = hi - lo
    val saturation = if (d <= 0f) 0f else d / (1f - abs(2 * lightness - 1f))
    return hueOf(red.toDouble(), green.toDouble(), blue.toDouble(), hi.toDouble(), lo.toDouble())
        .toFloat() to saturation.coerceIn(0f, 1f)
}

/** The colour of [hue] and [saturation] (HSL) whose relative luminance is [target], found by bisection. */
private fun withLuminance(hue: Float, saturation: Float, target: Double): Color {
    var lo = 0f
    var hi = 1f
    repeat(BISECT_STEPS) {
        val mid = (lo + hi) / 2
        if (Color.hsl(hue, saturation, mid).relativeLuminance() < target) lo = mid else hi = mid
    }
    return Color.hsl(hue, saturation, lo)
}

private const val HUE_BINS = 24
private const val MIN_VALUE = 0.12
private const val MAX_VALUE = 0.92
private const val EXPOSURE_FLOOR = 0.05
private const val GREY_WEIGHT = 0.02
private const val SAMPLE_WIDTH = 32
private const val SAMPLE_HEIGHT = 18
private const val BISECT_STEPS = 24
