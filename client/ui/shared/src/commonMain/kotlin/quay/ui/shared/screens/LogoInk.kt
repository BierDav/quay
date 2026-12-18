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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.lerp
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

    /** The filter that draws the logo so, on [background] in [ink]. */
    fun filter(ink: Color): ColorFilter? = when (this) {
        Original -> null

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
    val parts = colouredParts(colours, width).filter { it.size >= shown.size * PART_SHARE }
    fun List<Color>.reads(lift: Float, contrast: Double): Boolean {
        val readable = count { contrastOf(lerp(it.copy(alpha = 1f), ink, lift), background) >= contrast }
        return readable >= size * READABLE_SHARE
    }
    fun reads(lift: Float, contrast: Double = MIN_CONTRAST): Boolean =
        shown.reads(lift, contrast) && parts.all { it.reads(lift, contrast) }
    if (reads(0f)) return LogoInk.Original
    val colourful = shown.count { it.saturation() >= COLOURFUL } >= shown.size * COLOURFUL_SHARE
    // A logo with a coloured part of its own is not one colour, so it keeps its colours and is lifted.
    if (!colourful && parts.isEmpty()) return LogoInk.Recolor
    // The least lift that makes it read, to a hundredth, aiming a little past the minimum so that rounding to 8 bits
    // and smoothing the logo's edges as it is scaled do not drop it back under.
    var low = 0f
    var high = 1f
    repeat(LIFT_STEPS) {
        val middle = (low + high) / 2
        if (reads(middle, LIFT_CONTRAST)) high = middle else low = middle
    }
    return LogoInk.Lift(high)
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
private fun colouredParts(colours: List<Color>, width: Int): Collection<List<Color>> {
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
        .groupBy { hues[it] }.values.map { part -> part.map { colours[it] } }
}

/** This pixel's [hueSector]; [GREY] when it is shown without a colour of its own, [NONE] when it is not shown. */
private fun Color.hueKey(): Int = when {
    alpha < HALF -> NONE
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

/** The logo's pixels, drawn small: enough to tell its colours apart. */
private fun Painter.samplePixels(): IntArray? = runCatching {
    val bitmap = ImageBitmap(SAMPLE_WIDTH, SAMPLE_HEIGHT)
    CanvasDrawScope().draw(
        Density(1f),
        LayoutDirection.Ltr,
        Canvas(bitmap),
        Size(SAMPLE_WIDTH.toFloat(), SAMPLE_HEIGHT.toFloat()),
    ) { draw(size) }
    val map = bitmap.toPixelMap()
    IntArray(SAMPLE_WIDTH * SAMPLE_HEIGHT) { map[it % SAMPLE_WIDTH, it / SAMPLE_WIDTH].toArgb() }
}.getOrNull()

/** What each logo turned out to need, by URL, so a logo seen before is inked right from its first frame. */
private val inks = mutableMapOf<String, LogoInk>()

/**
 * A title's logo from [url], inked so it reads on [background] ([LogoInk]); [onError] when it does not load. The
 * caller sizes it.
 *
 * An inked logo is judged against [background], but a hero draws it over the title's artwork, which its scrim only
 * partly covers towards the logo's far end: there "Your Christmas or Mine 2"'s green sat on bright snow. So an inked
 * logo stands on a soft ground of [background], and is seen on the page it was judged against. A logo that reads as
 * it is stays as it is.
 */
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
    var logoInk by remember(url) { mutableStateOf(inks[url]) }
    var logoSize by remember(url) { mutableStateOf(Size.Unspecified) }
    val grounded = logoInk.let { it != null && it != LogoInk.Original } &&
        logoSize.isSpecified && logoSize.width > 0f && logoSize.height > 0f
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        contentScale = ContentScale.Fit,
        alignment = alignment,
        colorFilter = logoInk?.filter(ink),
        // Hidden until it is known how to ink it, so a dark logo never flashes up unreadable.
        alpha = if (logoInk == null) 0f else 1f,
        onSuccess = { state ->
            logoSize = state.painter.intrinsicSize
            if (logoInk == null) {
                val found = state.painter.samplePixels()?.let { logoInk(it, background, ink) } ?: LogoInk.Original
                inks[url] = found
                logoInk = found
            }
        },
        onError = { onError() },
        modifier = if (grounded) {
            modifier
                .dropShadow(
                    FittedShape(logoSize, alignment, rounded = true),
                    Shadow(radius = GROUND_RADIUS, color = background, spread = GROUND_SPREAD, alpha = GROUND_ALPHA),
                )
                .dropShadow(
                    FittedShape(logoSize, alignment, rounded = false),
                    Shadow(radius = CORE_RADIUS, color = background, spread = CORE_SPREAD),
                )
        } else {
            modifier
        },
    )
}

/** Where a [picture]-sized image is drawn, fitted ([ContentScale.Fit]) into a box at [alignment]; [rounded]-ended. */
private data class FittedShape(val picture: Size, val alignment: Alignment, val rounded: Boolean) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val fitted = picture * ContentScale.Fit.computeScaleFactor(picture, size)
        val box = IntSize(size.width.roundToInt(), size.height.roundToInt())
        val at = alignment.align(IntSize(fitted.width.roundToInt(), fitted.height.roundToInt()), box, layoutDirection)
        val area = Rect(Offset(at.x.toFloat(), at.y.toFloat()), fitted)
        return if (rounded) Outline.Rounded(RoundRect(area, CornerRadius(area.height / 2))) else Outline.Rectangle(area)
    }
}

/**
 * The ground under an inked logo: a soft halo, grown [GROUND_SPREAD] past it and blurred over [GROUND_RADIUS] at
 * [GROUND_ALPHA], and within it an opaque core that hugs the logo's bounds, grown [CORE_SPREAD] and blurred only over
 * [CORE_RADIUS], so it hides the artwork wholly behind the lettering out to its ends: on a dark page, a tenth of
 * bright snow showing through is enough to cost a lifted logo its contrast.
 */
private val GROUND_RADIUS = 32.dp
private val GROUND_SPREAD = 16.dp
private const val GROUND_ALPHA = 0.9f
private val CORE_RADIUS = 12.dp
private val CORE_SPREAD = 20.dp

/** WCAG's minimum for large text and graphics. */
private const val MIN_CONTRAST = 3.0

/** What a lifted logo aims for: [MIN_CONTRAST] with headroom. */
private const val LIFT_CONTRAST = 3.3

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
