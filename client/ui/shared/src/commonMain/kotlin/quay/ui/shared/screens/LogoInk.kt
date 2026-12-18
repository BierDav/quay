package quay.ui.shared.screens

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.times
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import quay.ui.shared.connect.contrastOf
import quay.ui.shared.connect.readablePixels
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * How a title's logo is inked so it reads on Quay's dark pages. TMDB's logos are transparent PNGs drawn for whatever
 * the studio had in mind, and some are black or dark ("The Other Woman"), which vanish on a dark hero. Quay looks at
 * the logo's own pixels once it loads: when too little of it stands out from [background], a logo of one colour
 * (black or grey lettering) is recoloured in the page's [ink], keeping its shape and edges; a coloured one is lifted
 * towards the ink only as far as it takes to read, so a dark red stays red. Logos that already read stay as they are.
 */
internal sealed interface LogoInk {
    /** The logo reads as it is. */
    data object Original : LogoInk

    /** The logo is of one colour: it is drawn wholly in the ink. */
    data object Recolor : LogoInk

    /** A coloured logo, lifted [amount] of the way (0 to 1) towards the ink. */
    data class Lift(val amount: Float) : LogoInk

    /** Separate lettering that needs a lift, keyed by its hue. */
    data class LiftParts(val amounts: Map<Int, Float>) : LogoInk {
        fun colour(pixel: Color, ink: Color): Color {
            val amount = amounts[pixel.hueKey(includeEdges = true)] ?: return pixel
            return lerp(pixel.copy(alpha = 1f), ink, amount).copy(alpha = pixel.alpha)
        }
    }

    /** The filter that draws the logo so, on [background] in [ink]. */
    fun filter(ink: Color): ColorFilter? = when (this) {
        Original, is LiftParts -> null

        Recolor -> ColorFilter.tint(ink, BlendMode.SrcIn)

        is Lift -> {
            val keep = 1f - amount
            ColorFilter.lighting(
                multiply = Color(keep, keep, keep),
                add = Color(ink.red * amount, ink.green * amount, ink.blue * amount),
            )
        }
    }
}

/**
 * The [LogoInk] for a logo of [pixels] (ARGB) on [background], with [ink] the page's text colour. Only pixels at least
 * half opaque count. It reads when [READABLE_SHARE] of them keep [MIN_CONTRAST] against the background, as large
 * text must, and so does each of its coloured parts ([colouredParts]). "Your Christmas or Mine 2" is red lettering
 * beside a dark green "Or Mine 2"; the red alone is most of the logo, but the green is lost on the dark page unless it
 * is lifted too. A logo with no such pixels at all is left alone. The pixels are rows [width] wide.
 */
internal fun logoInk(pixels: IntArray, background: Color, ink: Color, width: Int = SAMPLE_WIDTH): LogoInk {
    val colours = pixels.map(::Color)
    val shown = colours.filter { it.alpha >= HALF }
    if (shown.isEmpty()) return LogoInk.Original
    val parts = colouredParts(colours, width).filterValues { it.size >= shown.size * PART_SHARE }
    fun List<Color>.reads(lift: Float, contrast: Double): Boolean {
        val readable = count { contrastOf(lerp(it.copy(alpha = 1f), ink, lift), background) >= contrast }
        return readable >= size * READABLE_SHARE
    }
    fun reads(lift: Float, contrast: Double = MIN_CONTRAST): Boolean =
        shown.reads(lift, contrast) && parts.values.all { it.reads(lift, contrast) }
    if (reads(0f)) return LogoInk.Original
    val colourful = shown.count { it.saturation() >= COLOURFUL } >= shown.size * COLOURFUL_SHARE
    // A logo with a coloured part of its own is not one colour, so it keeps its colours and is lifted.
    if (!colourful && parts.isEmpty()) return LogoInk.Recolor
    val darkParts = parts.filterValues { !it.reads(0f, MIN_CONTRAST) }
    return if (darkParts.isNotEmpty() && darkParts.size < parts.size) {
        LogoInk.LiftParts(darkParts.mapValues { (_, part) -> liftUntil { part.reads(it, PART_CONTRAST) } })
    } else {
        LogoInk.Lift(liftUntil { reads(it, LIFT_CONTRAST) })
    }
}

/** Find the least lift that leaves enough contrast after scaling and rounding. */
private inline fun liftUntil(reads: (Float) -> Boolean): Float {
    var low = 0f
    var high = 1f
    repeat(LIFT_STEPS) {
        val middle = (low + high) / 2
        if (reads(middle)) high = middle else low = middle
    }
    return high
}

private fun Color.saturation(): Float {
    val hi = max(red, max(green, blue))
    val lo = min(red, min(green, blue))
    return if (hi <= 0f) 0f else (hi - lo) / hi
}

/**
 * The logo's [colours] (rows [width] wide) of each hue that stand apart as a part of their own, like a word set in a
 * colour of its own: solid pixels with no pixel of another colour within [NEAR] of them. An outline or a shadow hugs
 * the lettering it belongs to, so it is not a part, and half-opaque edges do not count.
 */
private fun colouredParts(colours: List<Color>, width: Int): Map<Int, List<Color>> {
    val hues = IntArray(colours.size) { colours[it].hueKey() }
    fun apart(index: Int): Boolean {
        val x = index % width
        val y = index / width
        val around = (-NEAR..NEAR).flatMap { dy -> (-NEAR..NEAR).map { dx -> dx to dy } }
            .filter { (dx, _) -> x + dx in 0 until width }
            .mapNotNull { (dx, dy) -> hues.getOrNull((y + dy) * width + x + dx) }
        return around.all { it == NONE || it == hues[index] }
    }
    return colours.indices.filter { hues[it] >= 0 && colours[it].alpha >= SOLID && apart(it) }
        .groupBy { hues[it] }.mapValues { (_, part) -> part.map { colours[it] } }
}

/** This pixel's [hueSector]; [GREY] when it is shown without a colour of its own, [NONE] when it is not shown. */
private fun Color.hueKey(includeEdges: Boolean = false): Int = when {
    alpha < if (includeEdges) MIN_ALPHA else HALF -> NONE
    saturation() < COLOURFUL -> GREY
    else -> hueSector()
}

/** Which of twelve 30° sectors of the colour wheel this colour's hue is in, red around 0°; for a colour, not a grey. */
private fun Color.hueSector(): Int {
    val hi = max(red, max(green, blue))
    val spread = hi - min(red, min(green, blue))
    val sixths = when (hi) {
        red -> ((green - blue) / spread).mod(6f)
        green -> (blue - red) / spread + 2f
        else -> (red - green) / spread + 4f
    }
    return ((sixths * 60f + 15f) / 30f).toInt() % 12
}

/** Samples a painter at a known size without changing its transparency. */
private fun Painter.samplePixels(width: Int, height: Int): IntArray? = runCatching {
    val bitmap = ImageBitmap(width, height)
    CanvasDrawScope().draw(
        Density(1f),
        LayoutDirection.Ltr,
        Canvas(bitmap),
        Size(width.toFloat(), height.toFloat()),
    ) { draw(size) }
    val map = bitmap.toPixelMap()
    IntArray(width * height) { map[it % width, it / width].toArgb() }
}.getOrNull()

/** The low-resolution outline follows the visible pixels and leaves the gaps in the logo open. */
private data class LogoShadow(val picture: Size, val alignment: Alignment, val pixels: IntArray) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val fitted = picture * ContentScale.Fit.computeScaleFactor(picture, size)
        val box = IntSize(size.width.roundToInt(), size.height.roundToInt())
        val at = alignment.align(IntSize(fitted.width.roundToInt(), fitted.height.roundToInt()), box, layoutDirection)
        val height = pixels.size / SHADOW_WIDTH
        val dx = fitted.width / SHADOW_WIDTH
        val dy = fitted.height / height
        val path = Path()
        for (row in 0 until height) {
            val top = at.y + row * dy
            var left = 0
            while (left < SHADOW_WIDTH) {
                if (Color(pixels[row * SHADOW_WIDTH + left]).alpha < HALF) {
                    left++
                    continue
                }
                var right = left + 1
                while (right < SHADOW_WIDTH && Color(pixels[row * SHADOW_WIDTH + right]).alpha >= HALF) right++
                path.addRect(Rect(at.x + left * dx, top, at.x + right * dx, top + dy))
                left = right
            }
        }
        return Outline.Generic(path)
    }
}

private fun Size.heightAt(width: Int): Int = (width * height / this.width).roundToInt().coerceAtLeast(1)

private fun Painter.liftParts(ink: Color, treatment: LogoInk.LiftParts): Painter {
    val size = intrinsicSize
    val scale = min(1f, MAX_LOGO_EDGE / max(size.width, size.height))
    val width = (size.width * scale).roundToInt().coerceAtLeast(1)
    val height = (size.height * scale).roundToInt().coerceAtLeast(1)
    val pixels = samplePixels(width, height) ?: return this
    for (index in pixels.indices) pixels[index] = treatment.colour(Color(pixels[index]), ink).toArgb()
    return BitmapPainter(logoBitmap(pixels, width, height))
}

internal expect fun logoBitmap(pixels: IntArray, width: Int, height: Int): ImageBitmap

private fun Painter.shadowFor(treatment: LogoInk, alignment: Alignment): LogoShadow? {
    val size = intrinsicSize
    if (treatment == LogoInk.Original || !size.isSpecified || size.isEmpty()) return null
    return samplePixels(SHADOW_WIDTH, size.heightAt(SHADOW_WIDTH).coerceAtMost(SHADOW_WIDTH))?.let {
        LogoShadow(size, alignment, it)
    }
}

/** A title's logo, inked for the page and given a close shadow wherever lettering needed help. */
@Composable
fun TitleLogoImage(
    url: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.Center,
    background: Color = MaterialTheme.colorScheme.background,
    onError: () -> Unit = {},
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val context = LocalPlatformContext.current
    val request = remember(url, context) { ImageRequest.Builder(context).data(url).readablePixels().build() }
    var treatment by remember(url, background, ink) { mutableStateOf<LogoInk?>(null) }
    var shadow by remember(url, alignment) { mutableStateOf<LogoShadow?>(null) }
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        contentScale = ContentScale.Fit,
        alignment = alignment,
        colorFilter = treatment?.filter(ink),
        alpha = if (treatment == null) 0f else 1f,
        transform = { state ->
            if (state is AsyncImagePainter.State.Success) {
                val painter = state.painter
                val size = painter.intrinsicSize
                val sampled = painter.samplePixels(SAMPLE_WIDTH, SAMPLE_HEIGHT)
                val found = sampled?.let { logoInk(it, background, ink) } ?: LogoInk.Original
                treatment = found
                shadow = painter.shadowFor(found, alignment)
                if (found is LogoInk.LiftParts && size.isSpecified && !size.isEmpty()) {
                    state.copy(painter = painter.liftParts(ink, found))
                } else {
                    state
                }
            } else {
                state
            }
        },
        onState = { if (it is AsyncImagePainter.State.Error) onError() },
        modifier = shadow?.let {
            modifier.dropShadow(it, Shadow(radius = 4.dp, color = background, spread = 5.dp))
        } ?: modifier,
    )
}

private const val SHADOW_WIDTH = 192
private const val MAX_LOGO_EDGE = 768
private const val MIN_ALPHA = 0.01f

/** WCAG's minimum for large text and graphics. */
private const val MIN_CONTRAST = 3.0

/** What a lifted logo aims for: [MIN_CONTRAST] with headroom. */
private const val LIFT_CONTRAST = 3.3
private const val PART_CONTRAST = 4.4

/** How much of a logo must keep [MIN_CONTRAST] for it to read: its letters, if not every shadow or outline. */
private const val READABLE_SHARE = 0.6f

/** A pixel this saturated has a colour of its own. */
private const val COLOURFUL = 0.25f

/** A logo with this much colour in it is coloured rather than black or grey lettering. */
private const val COLOURFUL_SHARE = 0.3f

/** A part of a logo in one hue this big must read by itself: a word, not an accent. */
private const val PART_SHARE = 0.2f

/** How far, in sampled pixels, a part's pixels stand from the logo's other colours: past an outline or a shadow. */
private const val NEAR = 2
private const val NONE = -2
private const val GREY = -1
private const val SOLID = 0.95f
private const val HALF = 0.5f
private const val LIFT_STEPS = 7
private const val SAMPLE_WIDTH = 96
private const val SAMPLE_HEIGHT = 32
