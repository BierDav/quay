package quay.ui.tv

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import quay.ui.shared.QuaySession
import quay.ui.shared.screens.SharedAccountScreen
import quay.ui.shared.screens.SharedSearchScreen
import quay.ui.theme.QuayTheme

/** Focus key of a reused shared screen as a whole: focusing it enters its first focusable element. */
internal const val TV_CONTENT_FOCUS = "content"

/**
 * Search, reusing the phone and desktop screen; picking a result opens its title page, and Back returns focus to that
 * result. [focusRequest] focuses the field (and opens the keyboard) when it changes to a positive value.
 */
@Composable
internal fun TvSearchScreen(
    session: TvSession,
    focus: TvFocusMemory,
    focusRequest: Int,
    onOpenTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    TvSharedScreen(focus, modifier) {
        SharedSearchScreen(
            platform = session.platform,
            onOpenTitle = onOpenTitle,
            focusRequest = focusRequest,
            resultModifier = { key -> Modifier.restorableFocus(focus, "result-$key") },
        )
    }
}

/** The account page, reusing the phone and desktop screen: profile, sync status, watch sync and sign-out. */
@Composable
internal fun TvAccountScreen(
    session: TvSession,
    focus: TvFocusMemory,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shared = QuaySession(session.name, session.server, session.store, session.library)
    TvSharedScreen(focus, modifier) {
        SharedAccountScreen(session = shared, platform = session.platform, onSignOut = onSignOut)
    }
}

/**
 * Ripple alphas with a focus highlight strong enough to see from the couch; Material's default (10%) is meant for
 * keyboards on a desk and is nearly invisible on a TV.
 */
private val TvRippleAlpha =
    RippleAlpha(draggedAlpha = 0.16f, focusedAlpha = 0.32f, hoveredAlpha = 0.08f, pressedAlpha = 0.4f)

/**
 * Hosts a Material 3 screen from `:ui:shared` on the TV: Quay's phone theme with a visible focus highlight,
 * overscan-safe margins, and D-pad up and down that leave text fields (which otherwise keep those keys for the cursor).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TvSharedScreen(focus: TvFocusMemory, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val focusManager = LocalFocusManager.current
    QuayTheme {
        CompositionLocalProvider(LocalRippleConfiguration provides RippleConfiguration(rippleAlpha = TvRippleAlpha)) {
            Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Box(
                    Modifier
                        .padding(top = TvSafeVertical, end = TvSafeHorizontal, bottom = TvSafeVertical)
                        .onPreviewKeyEvent { event ->
                            val direction = when (event.key) {
                                Key.DirectionDown -> FocusDirection.Down
                                Key.DirectionUp -> FocusDirection.Up
                                else -> return@onPreviewKeyEvent false
                            }
                            event.type == KeyEventType.KeyDown && focusManager.moveFocus(direction)
                        }
                        .restorableFocus(focus, TV_CONTENT_FOCUS, track = false)
                        .focusGroup(),
                ) { content() }
            }
        }
    }
}
