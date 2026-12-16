package quay.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.Font
import quay.ui.resources.Res
import quay.ui.resources.google_sans

/**
 * Platform-neutral color tokens shared across mobile/desktop Material 3 and
 * Compose for TV without pulling mobile Material 3 into `:ui:tv`.
 */
object QuayPalette {
    val Primary = Color(0xFFD8D8D8)
    val OnPrimary = Color(0xFF252525)
    val PrimaryContainer = Color(0xFF434343)
    val OnPrimaryContainer = Color(0xFFF3F3F3)
    val Secondary = Color(0xFFC4C4C4)
    val OnSecondary = Color(0xFF303030)
    val SecondaryContainer = Color(0xFF363636)
    val OnSecondaryContainer = Color(0xFFE8E8E8)
    val Tertiary = Color(0xFFBABABA)
    val OnTertiary = Color(0xFF292929)
    val Background = Color(0xFF121212)
    val OnBackground = Color(0xFFF1F1F1)
    val Surface = Background
    val OnSurface = OnBackground
    val SurfaceVariant = Color(0xFF292929)
    val OnSurfaceVariant = Color(0xFFBDBDBD)
    val SurfaceContainerLowest = Color(0xFF0C0C0C)
    val SurfaceContainerLow = Color(0xFF191919)
    val SurfaceContainer = Color(0xFF202020)
    val SurfaceContainerHigh = Color(0xFF2A2A2A)
    val SurfaceContainerHighest = Color(0xFF343434)
    val Outline = Color(0xFF777777)
    val OutlineVariant = Color(0xFF444444)
}

/**
 * Platform-neutral typography scale built from Quay's bundled variable Google Sans font.
 */
@Immutable
data class QuayTypographyTokens(
    val displayLarge: TextStyle,
    val displayMedium: TextStyle,
    val displaySmall: TextStyle,
    val headlineLarge: TextStyle,
    val headlineMedium: TextStyle,
    val headlineSmall: TextStyle,
    val titleLarge: TextStyle,
    val titleMedium: TextStyle,
    val titleSmall: TextStyle,
    val bodyLarge: TextStyle,
    val bodyMedium: TextStyle,
    val bodySmall: TextStyle,
    val labelLarge: TextStyle,
    val labelMedium: TextStyle,
    val labelSmall: TextStyle,
)

/**
 * Neutral surfaces and controls let the artwork carry the color.
 */
val QuayDarkColorScheme = darkColorScheme(
    primary = QuayPalette.Primary,
    onPrimary = QuayPalette.OnPrimary,
    primaryContainer = QuayPalette.PrimaryContainer,
    onPrimaryContainer = QuayPalette.OnPrimaryContainer,
    secondary = QuayPalette.Secondary,
    onSecondary = QuayPalette.OnSecondary,
    secondaryContainer = QuayPalette.SecondaryContainer,
    onSecondaryContainer = QuayPalette.OnSecondaryContainer,
    tertiary = QuayPalette.Tertiary,
    onTertiary = QuayPalette.OnTertiary,
    tertiaryContainer = QuayPalette.SecondaryContainer,
    onTertiaryContainer = QuayPalette.OnSecondaryContainer,
    background = QuayPalette.Background,
    onBackground = QuayPalette.OnBackground,
    surface = QuayPalette.Surface,
    onSurface = QuayPalette.OnSurface,
    surfaceVariant = QuayPalette.SurfaceVariant,
    onSurfaceVariant = QuayPalette.OnSurfaceVariant,
    surfaceTint = QuayPalette.Primary,
    inverseSurface = QuayPalette.OnSurface,
    inverseOnSurface = QuayPalette.OnPrimary,
    inversePrimary = Color(0xFF555555),
    surfaceDim = QuayPalette.Surface,
    surfaceBright = Color(0xFF3B3B3B),
    surfaceContainerLowest = QuayPalette.SurfaceContainerLowest,
    surfaceContainerLow = QuayPalette.SurfaceContainerLow,
    surfaceContainer = QuayPalette.SurfaceContainer,
    surfaceContainerHigh = QuayPalette.SurfaceContainerHigh,
    surfaceContainerHighest = QuayPalette.SurfaceContainerHighest,
    primaryFixed = QuayPalette.OnPrimaryContainer,
    primaryFixedDim = QuayPalette.Primary,
    onPrimaryFixed = QuayPalette.OnPrimary,
    onPrimaryFixedVariant = QuayPalette.PrimaryContainer,
    secondaryFixed = QuayPalette.OnSecondaryContainer,
    secondaryFixedDim = QuayPalette.Secondary,
    onSecondaryFixed = QuayPalette.OnSecondary,
    onSecondaryFixedVariant = QuayPalette.SecondaryContainer,
    tertiaryFixed = QuayPalette.OnSecondaryContainer,
    tertiaryFixedDim = QuayPalette.Tertiary,
    onTertiaryFixed = QuayPalette.OnTertiary,
    onTertiaryFixedVariant = QuayPalette.SecondaryContainer,
    outline = QuayPalette.Outline,
    outlineVariant = QuayPalette.OutlineVariant,
)

@Composable
fun rememberGoogleSansFontFamily(): FontFamily {
    // The font is no thinner than 400; its grade axis thins the strokes for a light weight without changing widths.
    val light = Font(
        resource = Res.font.google_sans,
        weight = FontWeight.Light,
        variationSettings = FontVariation.Settings(
            FontVariation.weight(FontWeight.Normal.weight),
            FontVariation.grade(LIGHT_GRADE),
        ),
    )
    val regular = Font(
        resource = Res.font.google_sans,
        weight = FontWeight.Normal,
        variationSettings = FontVariation.Settings(FontVariation.weight(FontWeight.Normal.weight)),
    )
    val medium = Font(
        resource = Res.font.google_sans,
        weight = FontWeight.Medium,
        variationSettings = FontVariation.Settings(FontVariation.weight(FontWeight.Medium.weight)),
    )
    val semiBold = Font(
        resource = Res.font.google_sans,
        weight = FontWeight.SemiBold,
        variationSettings = FontVariation.Settings(FontVariation.weight(FontWeight.SemiBold.weight)),
    )
    val bold = Font(
        resource = Res.font.google_sans,
        weight = FontWeight.Bold,
        variationSettings = FontVariation.Settings(FontVariation.weight(FontWeight.Bold.weight)),
    )
    return remember(light, regular, medium, semiBold, bold) {
        FontFamily(light, regular, medium, semiBold, bold)
    }
}

@Composable
fun rememberQuayTypographyTokens(): QuayTypographyTokens {
    val fontFamily = rememberGoogleSansFontFamily()
    return remember(fontFamily) {
        QuayTypographyTokens(
            displayLarge = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 57.sp,
                lineHeight = 64.sp,
            ),
            displayMedium = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 45.sp,
                lineHeight = 52.sp,
            ),
            displaySmall = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 36.sp,
                lineHeight = 44.sp,
            ),
            headlineLarge = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 32.sp,
                lineHeight = 40.sp,
            ),
            headlineMedium = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 28.sp,
                lineHeight = 36.sp,
            ),
            headlineSmall = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 24.sp,
                lineHeight = 32.sp,
            ),
            titleLarge = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 22.sp,
                lineHeight = 28.sp,
            ),
            titleMedium = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 16.sp,
                lineHeight = 24.sp,
            ),
            titleSmall = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            ),
            bodyLarge = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 16.sp,
                lineHeight = 24.sp,
            ),
            bodyMedium = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            ),
            bodySmall = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            ),
            labelLarge = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            ),
            labelMedium = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            ),
            labelSmall = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            ),
        )
    }
}

@Composable
fun rememberQuayTypography(): Typography {
    val tokens = rememberQuayTypographyTokens()
    return remember(tokens) {
        Typography(
            displayLarge = tokens.displayLarge,
            displayMedium = tokens.displayMedium,
            displaySmall = tokens.displaySmall,
            headlineLarge = tokens.headlineLarge,
            headlineMedium = tokens.headlineMedium,
            headlineSmall = tokens.headlineSmall,
            titleLarge = tokens.titleLarge,
            titleMedium = tokens.titleMedium,
            titleSmall = tokens.titleSmall,
            bodyLarge = tokens.bodyLarge,
            bodyMedium = tokens.bodyMedium,
            bodySmall = tokens.bodySmall,
            labelLarge = tokens.labelLarge,
            labelMedium = tokens.labelMedium,
            labelSmall = tokens.labelSmall,
        )
    }
}

@Composable
fun QuayTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = QuayDarkColorScheme,
        motionScheme = MotionScheme.expressive(),
        typography = rememberQuayTypography(),
        content = content,
    )
}

/** The font's lowest grade, which [rememberGoogleSansFontFamily] uses for [FontWeight.Light]. */
private const val LIGHT_GRADE = -50
