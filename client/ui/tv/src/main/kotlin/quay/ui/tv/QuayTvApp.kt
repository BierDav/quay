package quay.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme
import quay.data.repository.LibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.home.HomeUiState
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

/** What the TV shows: a splash while the profile opens, sign-in, or the signed-in app. */
sealed interface TvAuthState {
    data object Loading : TvAuthState

    data class SignedOut(val server: String, val error: String? = null) : TvAuthState

    data class SignedIn(val session: TvSession) : TvAuthState
}

/** The signed-in profile and the host platform the TV screens read from and play through. */
data class TvSession(
    val name: String,
    val store: ProfileSyncStore,
    val library: LibraryRepository,
    val platform: QuayPlatformBridge,
)

private sealed interface TvRoute {
    data object Home : TvRoute

    data class Title(val titleId: String) : TvRoute
}

/** One screen on the back stack, with the focus it should get back when the user returns to it. */
private class TvEntry(val id: Int, val route: TvRoute) {
    val focus = TvFocusMemory(
        when (route) {
            TvRoute.Home -> HOME_INITIAL_FOCUS
            is TvRoute.Title -> TITLE_INITIAL_FOCUS
        },
    )
}

/**
 * 10-foot Android TV root: sign-in, then Home and title pages driven by the D-pad, reusing [HomeViewModel] and the
 * shared data layer from `:ui:shared` inside Compose for TV's `androidx.tv.material3.MaterialTheme`.
 */
@Composable
fun QuayTvApp(
    auth: TvAuthState,
    homeViewModel: HomeViewModel,
    signIn: TvSignIn,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val homeState by homeViewModel.uiState.collectAsStateWithLifecycle()
    MaterialTheme(
        colorScheme = QuayTvDarkColorScheme,
        typography = rememberQuayTvTypography(),
    ) {
        Surface(modifier = modifier.fillMaxSize()) {
            when (auth) {
                TvAuthState.Loading -> TvLoadingScreen()

                is TvAuthState.SignedOut -> TvSignInScreen(auth.server, auth.error, signIn)

                is TvAuthState.SignedIn -> key(auth.session.store) {
                    TvSignedInApp(auth.session, homeState, onSignOut)
                }
            }
        }
    }
}

@Composable
private fun TvSignedInApp(
    session: TvSession,
    homeState: HomeUiState,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var nextId by remember { mutableIntStateOf(1) }
    val backStack = remember { mutableStateListOf(TvEntry(0, TvRoute.Home)) }
    val holder = rememberSaveableStateHolder()
    val open: (String) -> Unit = { titleId ->
        backStack.add(TvEntry(nextId++, TvRoute.Title(titleId)))
    }
    BackHandler(enabled = backStack.size > 1) {
        val closed = backStack.removeAt(backStack.lastIndex)
        holder.removeState(closed.id)
        backStack.last().focus.restore(fallback = null)
    }
    val entry = backStack.last()
    Box(modifier.fillMaxSize()) {
        holder.SaveableStateProvider(entry.id) {
            when (val route = entry.route) {
                TvRoute.Home -> TvHomeScreen(homeState, session, entry.focus, open, onSignOut)
                is TvRoute.Title -> TvTitleScreen(route.titleId, session, entry.focus, open)
            }
        }
    }
}
