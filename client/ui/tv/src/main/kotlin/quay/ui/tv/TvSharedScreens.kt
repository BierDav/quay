package quay.ui.tv

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_open
import quay.ui.resources.connect_tv_allow
import quay.ui.resources.connect_tv_allowed
import quay.ui.resources.connect_tv_background
import quay.ui.resources.connect_tv_background_body
import quay.ui.shared.QuaySession
import quay.ui.shared.screens.SharedAccountScreen
import quay.ui.shared.screens.SharedSearchScreen
import quay.ui.theme.QuayTheme
import androidx.tv.material3.Text as TvText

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
    val shared = QuaySession(
        session.name,
        session.server,
        session.store,
        session.library,
        onSwitchProfile = session.onSwitchProfile,
    )
    TvSharedScreen(focus, modifier) {
        SharedAccountScreen(session = shared, platform = session.platform, onSignOut = onSignOut, signInTvs = false) {
            session.connectAccess?.let { TvConnectSection(it) }
        }
    }
}

/** Quay Connect on the TV: whether a phone can start playback here while another app is in front. */
@Composable
private fun TvConnectSection(access: TvConnectAccess) {
    var allowed by remember { mutableStateOf(access.isAllowed()) }
    // Back from the TV's settings: read it again.
    LifecycleResumeEffect(access) {
        allowed = access.isAllowed()
        onPauseOrDispose {}
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        HorizontalDivider()
        Text(quayString(Res.string.connect_open), style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 16.dp)) {
                Text(quayString(Res.string.connect_tv_background), style = MaterialTheme.typography.bodyLarge)
                Text(
                    quayString(Res.string.connect_tv_background_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (allowed) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.Rounded.Check, contentDescription = null)
                    Text(quayString(Res.string.connect_tv_allowed), style = MaterialTheme.typography.labelLarge)
                }
            } else {
                // Compose for TV's Text, so the label takes the button's ink.
                TvButton(onClick = access.allow, outlined = true) { TvText(quayString(Res.string.connect_tv_allow)) }
            }
        }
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
