package quay.ui.tv

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme
import quay.data.repository.LibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.ProvideArtwork
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.home.HomeLibrary
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.home.rememberHomeLibrary
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.LocalTitlePreferenceScope
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.tv.TvPlayerDock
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

/** What the TV shows: a splash while the profile opens, the profile picker, sign-in, or the signed-in app. */
sealed interface TvAuthState {
    data object Loading : TvAuthState

    /** Several profiles are signed in on the TV: whoever watches picks theirs, or adds another. */
    data class ChoosingProfile(val profiles: List<ProfileChoice>, val error: String? = null) : TvAuthState

    /** [canGoBack]: other profiles are signed in here, so signing in adds one and may be left for them. */
    data class SignedOut(val server: String, val error: String? = null, val canGoBack: Boolean = false) : TvAuthState

    data class SignedIn(val session: TvSession) : TvAuthState
}

/** What can be done with the profiles signed in on the TV; [back] leaves signing in another one for the picker. */
interface TvProfiles : ProfileActions {
    fun back()
}

/** The signed-in profile and the host platform the TV screens read from and play through. */
data class TvSession(
    val name: String,
    val server: String,
    val store: ProfileSyncStore,
    val library: LibraryRepository,
    val platform: QuayPlatformBridge,
    /** Whether phones may start playback here while Quay is in the background, or null where nothing stops them. */
    val connectAccess: TvConnectAccess? = null,
    /** The profiles signed in on the TV, this one among them. */
    val profiles: DeviceProfiles,
    /** What went wrong with them last, such as signing one out while offline. */
    val error: String? = null,
    /** Where the app stood when it last quit, to open there again, and keeps where it stands now. */
    val uiState: UiStateKeeper? = null,
)

/**
 * Android stops an app in the background from opening its player, so a phone's Play would reach the TV and do
 * nothing. "Display over other apps" lifts that; [isAllowed] tells whether the TV has it and [allow] opens the
 * TV's setting for it.
 */
class TvConnectAccess(val isAllowed: () -> Boolean, val allow: () -> Unit)

/**
 * 10-foot Android TV root: sign-in, then Home and title pages driven by the D-pad, reusing [HomeViewModel] and the
 * shared data layer from `:ui:shared` inside Compose for TV's `androidx.tv.material3.MaterialTheme`.
 */
@OptIn(ExperimentalFoundationApi::class) // LocalBringIntoViewSpec
@Composable
fun QuayTvApp(
    auth: TvAuthState,
    homeViewModel: HomeViewModel,
    signIn: TvSignIn,
    modifier: Modifier = Modifier,
    profiles: TvProfiles? = null,
    /** The player docked in a corner while the pages are browsed, which the sidebar's "Now playing" brings back. */
    dock: TvPlayerDock? = null,
) {
    val library = rememberHomeLibrary(homeViewModel)
    MaterialTheme(
        colorScheme = QuayTvDarkColorScheme,
        typography = rememberQuayTvTypography(),
    ) {
        Surface(modifier = modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalBringIntoViewSpec provides TvFocusScroll) {
                QuayTvContent(auth, library, signIn, profiles, dock)
            }
        }
    }
}

/**
 * How lists glide to the item the remote focuses: only as far as shows it, as on a phone. Android TV's own rule keeps
 * the focused item 30% from the edge, so every press scrolled and redrew the rows on the TV's slow chip.
 */
private object TvFocusScroll : BringIntoViewSpec

@Composable
private fun QuayTvContent(
    auth: TvAuthState,
    library: HomeLibrary,
    signIn: TvSignIn,
    profiles: TvProfiles?,
    dock: TvPlayerDock?,
) {
    when (auth) {
        TvAuthState.Loading -> TvLoadingScreen()

        is TvAuthState.ChoosingProfile -> profiles?.let { TvProfileGate(DeviceProfiles(auth.profiles, it), auth.error) }

        is TvAuthState.SignedOut ->
            TvSignInScreen(
                auth.server,
                auth.error,
                signIn,
                onBack = profiles?.takeIf {
                    auth.canGoBack
                }?.let { it::back },
            )

        // Saved pages and choices belong to one server's profile: another profile signed in after Android recreated
        // the activity starts clean instead of taking over the one before.
        is TvAuthState.SignedIn -> key(auth.session.server, auth.session.store.profileId.value) {
            ProvideArtwork(auth.session.store) {
                CompositionLocalProvider(LocalTitlePreferenceScope provides rememberCoroutineScope()) {
                    TvSignedInApp(auth.session, library, dock = dock)
                }
            }
        }
    }
}
