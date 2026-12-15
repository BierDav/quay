package quay.ui.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme
import quay.ui.shared.home.HomeViewModel
import quay.ui.theme.QuayPalette
import quay.ui.theme.rememberQuayTypographyTokens

private val QuayTvDarkColorScheme = darkColorScheme(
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
    border = QuayPalette.Outline,
    borderVariant = QuayPalette.OutlineVariant,
)

@Composable
private fun rememberQuayTvTypography(): Typography {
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

/**
 * 10-foot Android TV root screen reusing [HomeViewModel] from `:ui:shared`
 * inside Compose for TV's `androidx.tv.material3.MaterialTheme`.
 */
@Composable
fun QuayTvApp(homeViewModel: HomeViewModel, modifier: Modifier = Modifier) {
    val state by homeViewModel.uiState.collectAsStateWithLifecycle()

    MaterialTheme(
        colorScheme = QuayTvDarkColorScheme,
        typography = rememberQuayTvTypography(),
    ) {
        Surface(modifier = modifier.fillMaxSize()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Quay TV (${state.titles.size} titles)",
                    style = MaterialTheme.typography.headlineMedium,
                )
            }
        }
    }
}
