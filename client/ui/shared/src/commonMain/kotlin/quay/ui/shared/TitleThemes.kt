package quay.ui.shared

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import com.materialkolor.dynamiccolor.ColorSpec
import com.materialkolor.dynamiccolor.DynamicScheme
import com.materialkolor.hct.Hct
import com.materialkolor.scheme.SchemeTonalSpot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import quay.ui.shared.connect.readablePixels
import quay.ui.shared.connect.themeColor

/**
 * The colour schemes of the titles opened so far, built once per title from its artwork's theme colour. A title's
 * page wears its scheme, and the navigation bar or rail the scheme of whichever page is on top; Quay's own neutral
 * scheme stands for every other page and any title not (yet) here.
 */
@Stable
internal class TitleThemes {
    private val schemes = mutableStateMapOf<String, ColorScheme>()

    fun scheme(titleId: String): ColorScheme? = schemes[titleId]

    fun put(titleId: String, scheme: ColorScheme) {
        schemes[titleId] = scheme
    }

    fun has(titleId: String) = titleId in schemes
}

/** The app's [TitleThemes], which title pages fill in from their artwork; null outside the app shell. */
@Suppress("CompositionLocalAllowlist") // Title pages, deep in the page stack, report their colours to the shell.
internal val LocalTitleThemes = staticCompositionLocalOf<TitleThemes?> { null }

/**
 * Reads the theme colour of [artworkUrl] (the title's backdrop) once it loads and gives [titleId] the scheme
 * seeded from it, built off the main thread. A title that already has its scheme is left alone.
 */
@Composable
internal fun ReportTitleSeed(titleId: String, artworkUrl: String?) {
    val themes = LocalTitleThemes.current ?: return
    if (themes.has(titleId) || artworkUrl == null) return
    val context = LocalPlatformContext.current
    val request = remember(artworkUrl, context) {
        ImageRequest.Builder(context).data(artworkUrl).size(SEED_WIDTH, SEED_HEIGHT).readablePixels().build()
    }
    val painter = rememberAsyncImagePainter(request)
    val state by painter.state.collectAsState()
    val loaded = (state as? AsyncImagePainter.State.Success)?.painter
    LaunchedEffect(titleId, loaded) {
        val seed = loaded?.themeColor() ?: return@LaunchedEffect
        val scheme = withContext(Dispatchers.Default) { titleColorScheme(seed) } ?: return@LaunchedEffect
        themes.put(titleId, scheme)
    }
}

/**
 * Gives [content], a title's page, [scheme], the title's, or the surrounding theme's until its artwork has given it
 * one, and eases every colour role to it with the theme's slow effects spring should it arrive while the page shows.
 */
@Composable
internal fun TitleTheme(scheme: ColorScheme?, content: @Composable () -> Unit) {
    val fallback = MaterialTheme.colorScheme
    SchemeTheme(rememberEasedScheme { scheme ?: fallback }, content)
}

/**
 * Gives [content] [eased]'s colours, the surrounding theme's without it. Only [content] recomposes as they ease, so
 * keep it to what wears them.
 */
@Composable
internal fun SchemeTheme(eased: EasedScheme?, content: @Composable () -> Unit) {
    if (eased == null) return content()
    MaterialTheme(
        colorScheme = eased.scheme,
        motionScheme = MaterialTheme.motionScheme,
        shapes = MaterialTheme.shapes,
        typography = MaterialTheme.typography,
        content = content,
    )
}

/**
 * A colour scheme that eases to [target] along the theme's slow effects spring whenever it changes, from the colours
 * on screen should it change again mid-way, and that a swipe can hold between two schemes in the meantime.
 */
@Composable
internal fun rememberEasedScheme(target: () -> ColorScheme): EasedScheme {
    val latest by rememberUpdatedState(target)
    val spec by rememberUpdatedState(MaterialTheme.motionScheme.slowEffectsSpec<Float>())
    // Read without subscribing the caller: only the effect below follows the target.
    val eased = remember { EasedScheme(Snapshot.withoutReadObservation(target)) }
    LaunchedEffect(eased) {
        // A swipe that takes the colours over stops the easing; letting go of it eases on from where it left them.
        snapshotFlow { latest() to eased.swiping }.collectLatest { (scheme, swiping) ->
            if (!swiping) eased.animateTo(scheme, spec)
        }
    }
    return eased
}

/**
 * See [rememberEasedScheme]. Read [scheme] only where the colours are worn, so nothing else recomposes as they ease.
 */
@Stable
internal class EasedScheme(initial: ColorScheme) {
    private var from by mutableStateOf(initial)
    private var to by mutableStateOf(initial)
    private var progress by mutableFloatStateOf(1f)
    private var held by mutableStateOf<Triple<ColorScheme, ColorScheme, Float>?>(null)

    /**
     * The colours right now, every role blended in Oklab. It changes only when they do, so a swipe between two pages
     * in the same colours recomposes nothing.
     */
    val scheme: ColorScheme by derivedStateOf(referentialEqualityPolicy()) {
        held?.let { (a, b, fraction) -> a.blend(b, fraction) } ?: from.blend(to, progress)
    }

    val swiping: Boolean get() = held != null

    suspend fun animateTo(target: ColorScheme, spec: AnimationSpec<Float>) {
        val start = scheme
        if (start === target) return
        from = start
        to = target
        progress = 0f
        animate(0f, 1f, animationSpec = spec) { value, _ -> progress = value }
    }

    /** Fingers hold the colours [fraction] of the way from [from] to [to]. */
    fun follow(from: ColorScheme, to: ColorScheme, fraction: Float) {
        held = Triple(from, to, fraction.coerceIn(0f, 1f))
    }

    /** Fingers let go: the colours ease on to the target from where they left them. */
    fun release() {
        if (held == null) return
        from = scheme
        progress = 0f
        held = null
    }
}

/**
 * The dark Material You scheme (tonal spot, 2025 spec) seeded by [seed], a title's theme colour, or null when [seed]
 * is too grey to say anything: black-and-white artwork keeps Quay's own neutral scheme rather than an invented hue.
 */
internal fun titleColorScheme(seed: Color): ColorScheme? {
    val hct = Hct.fromInt(seed.toArgb())
    if (hct.chroma < MIN_SEED_CHROMA) return null
    return SchemeTonalSpot(
        hct,
        isDark = true,
        contrastLevel = 0.0,
        specVersion = ColorSpec.SpecVersion.SPEC_2025,
    ).toColorScheme()
}

/** Below this HCT chroma a theme colour is grey, whatever its hue. */
private const val MIN_SEED_CHROMA = 8.0

/** How large the artwork is decoded to read its theme colour; [themeColor] samples it smaller still. */
private const val SEED_WIDTH = 96
private const val SEED_HEIGHT = 54

private fun DynamicScheme.toColorScheme() = ColorScheme(
    primary = Color(primary),
    onPrimary = Color(onPrimary),
    primaryContainer = Color(primaryContainer),
    onPrimaryContainer = Color(onPrimaryContainer),
    inversePrimary = Color(inversePrimary),
    secondary = Color(secondary),
    onSecondary = Color(onSecondary),
    secondaryContainer = Color(secondaryContainer),
    onSecondaryContainer = Color(onSecondaryContainer),
    tertiary = Color(tertiary),
    onTertiary = Color(onTertiary),
    tertiaryContainer = Color(tertiaryContainer),
    onTertiaryContainer = Color(onTertiaryContainer),
    background = Color(background),
    onBackground = Color(onBackground),
    surface = Color(surface),
    onSurface = Color(onSurface),
    surfaceVariant = Color(surfaceVariant),
    onSurfaceVariant = Color(onSurfaceVariant),
    surfaceTint = Color(surfaceTint),
    inverseSurface = Color(inverseSurface),
    inverseOnSurface = Color(inverseOnSurface),
    error = Color(error),
    onError = Color(onError),
    errorContainer = Color(errorContainer),
    onErrorContainer = Color(onErrorContainer),
    outline = Color(outline),
    outlineVariant = Color(outlineVariant),
    scrim = Color(scrim),
    surfaceBright = Color(surfaceBright),
    surfaceContainer = Color(surfaceContainer),
    surfaceContainerHigh = Color(surfaceContainerHigh),
    surfaceContainerHighest = Color(surfaceContainerHighest),
    surfaceContainerLow = Color(surfaceContainerLow),
    surfaceContainerLowest = Color(surfaceContainerLowest),
    surfaceDim = Color(surfaceDim),
    primaryFixed = Color(primaryFixed),
    primaryFixedDim = Color(primaryFixedDim),
    onPrimaryFixed = Color(onPrimaryFixed),
    onPrimaryFixedVariant = Color(onPrimaryFixedVariant),
    secondaryFixed = Color(secondaryFixed),
    secondaryFixedDim = Color(secondaryFixedDim),
    onSecondaryFixed = Color(onSecondaryFixed),
    onSecondaryFixedVariant = Color(onSecondaryFixedVariant),
    tertiaryFixed = Color(tertiaryFixed),
    tertiaryFixedDim = Color(tertiaryFixedDim),
    onTertiaryFixed = Color(onTertiaryFixed),
    onTertiaryFixedVariant = Color(onTertiaryFixedVariant),
)

/** Every role of this scheme [fraction] of the way to [other]'s. */
@Suppress("LongMethod") // One line per colour role.
private fun ColorScheme.blend(other: ColorScheme, fraction: Float): ColorScheme {
    if (fraction <= 0f) return this
    if (fraction >= 1f || this === other) return other
    fun mix(a: Color, b: Color) = lerp(a, b, fraction)
    return ColorScheme(
        primary = mix(primary, other.primary),
        onPrimary = mix(onPrimary, other.onPrimary),
        primaryContainer = mix(primaryContainer, other.primaryContainer),
        onPrimaryContainer = mix(onPrimaryContainer, other.onPrimaryContainer),
        inversePrimary = mix(inversePrimary, other.inversePrimary),
        secondary = mix(secondary, other.secondary),
        onSecondary = mix(onSecondary, other.onSecondary),
        secondaryContainer = mix(secondaryContainer, other.secondaryContainer),
        onSecondaryContainer = mix(onSecondaryContainer, other.onSecondaryContainer),
        tertiary = mix(tertiary, other.tertiary),
        onTertiary = mix(onTertiary, other.onTertiary),
        tertiaryContainer = mix(tertiaryContainer, other.tertiaryContainer),
        onTertiaryContainer = mix(onTertiaryContainer, other.onTertiaryContainer),
        background = mix(background, other.background),
        onBackground = mix(onBackground, other.onBackground),
        surface = mix(surface, other.surface),
        onSurface = mix(onSurface, other.onSurface),
        surfaceVariant = mix(surfaceVariant, other.surfaceVariant),
        onSurfaceVariant = mix(onSurfaceVariant, other.onSurfaceVariant),
        surfaceTint = mix(surfaceTint, other.surfaceTint),
        inverseSurface = mix(inverseSurface, other.inverseSurface),
        inverseOnSurface = mix(inverseOnSurface, other.inverseOnSurface),
        error = mix(error, other.error),
        onError = mix(onError, other.onError),
        errorContainer = mix(errorContainer, other.errorContainer),
        onErrorContainer = mix(onErrorContainer, other.onErrorContainer),
        outline = mix(outline, other.outline),
        outlineVariant = mix(outlineVariant, other.outlineVariant),
        scrim = mix(scrim, other.scrim),
        surfaceBright = mix(surfaceBright, other.surfaceBright),
        surfaceContainer = mix(surfaceContainer, other.surfaceContainer),
        surfaceContainerHigh = mix(surfaceContainerHigh, other.surfaceContainerHigh),
        surfaceContainerHighest = mix(surfaceContainerHighest, other.surfaceContainerHighest),
        surfaceContainerLow = mix(surfaceContainerLow, other.surfaceContainerLow),
        surfaceContainerLowest = mix(surfaceContainerLowest, other.surfaceContainerLowest),
        surfaceDim = mix(surfaceDim, other.surfaceDim),
        primaryFixed = mix(primaryFixed, other.primaryFixed),
        primaryFixedDim = mix(primaryFixedDim, other.primaryFixedDim),
        onPrimaryFixed = mix(onPrimaryFixed, other.onPrimaryFixed),
        onPrimaryFixedVariant = mix(onPrimaryFixedVariant, other.onPrimaryFixedVariant),
        secondaryFixed = mix(secondaryFixed, other.secondaryFixed),
        secondaryFixedDim = mix(secondaryFixedDim, other.secondaryFixedDim),
        onSecondaryFixed = mix(onSecondaryFixed, other.onSecondaryFixed),
        onSecondaryFixedVariant = mix(onSecondaryFixedVariant, other.onSecondaryFixedVariant),
        tertiaryFixed = mix(tertiaryFixed, other.tertiaryFixed),
        tertiaryFixedDim = mix(tertiaryFixedDim, other.tertiaryFixedDim),
        onTertiaryFixed = mix(onTertiaryFixed, other.onTertiaryFixed),
        onTertiaryFixedVariant = mix(onTertiaryFixedVariant, other.onTertiaryFixedVariant),
    )
}
