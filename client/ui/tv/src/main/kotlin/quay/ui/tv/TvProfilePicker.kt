package quay.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.profiles_add
import quay.ui.resources.profiles_body
import quay.ui.resources.profiles_default
import quay.ui.resources.profiles_title
import quay.ui.resources.settings_title
import quay.ui.shared.screens.ADD_PROFILE_TAG
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.ProfilePhoto
import quay.ui.shared.screens.profileTileTag
import quay.ui.shared.tv.TvLazyRow

/**
 * "Who's watching?" on the TV: a card for each profile signed in on it, one to add one, and the settings above them.
 * [open] is the profile open now, if any, which wears a check. [focus] returns to that one, or else the first.
 */
@Composable
internal fun TvProfilePicker(
    profiles: List<ProfileChoice>,
    error: String?,
    onPick: (ProfileChoice) -> Unit,
    onAdd: () -> Unit,
    onSettings: () -> Unit,
    focus: TvFocusMemory,
    modifier: Modifier = Modifier,
    open: ProfileChoice? = null,
) {
    Box(modifier.fillMaxSize().padding(vertical = TvSafeVertical)) {
        TvButton(
            onClick = onSettings,
            modifier = Modifier.align(Alignment.TopEnd).padding(end = TvSafeHorizontal),
            contentPadding = TvButtonWithIconPadding,
        ) {
            Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.padding(end = 8.dp).size(20.dp))
            Text(quayString(Res.string.settings_title))
        }
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(quayString(Res.string.profiles_title), style = MaterialTheme.typography.displaySmall)
            Text(
                quayString(Res.string.profiles_body),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val first = open ?: profiles.firstOrNull()
            // The open profile needs to be composed before it can take initial focus, even far along the row.
            val start = profiles.indexOfFirst { it == first }.coerceAtLeast(0)
            val state = rememberLazyListState(start)
            ScrollToRestoredFocus(focus, state, start) { key -> start.takeIf { key == TV_CONTENT_FOCUS } }
            TvLazyRow(
                state = state,
                contentPadding = PaddingValues(horizontal = TvSafeHorizontal, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                items(profiles, key = ::profileTileTag) { profile ->
                    val initial = if (profile == first) {
                        Modifier.restorableFocus(focus, TV_CONTENT_FOCUS, track = false)
                    } else {
                        Modifier
                    }
                    TvProfileCard(
                        name = profile.name,
                        onClick = { onPick(profile) },
                        modifier = initial.testTag(profileTileTag(profile)),
                        open = profile == open,
                        default = profile.default,
                    ) {
                        ProfilePhoto(profile, Modifier.fillMaxSize()) { initial ->
                            Text(
                                initial,
                                style = MaterialTheme.typography.displayMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                }
                item {
                    TvProfileCard(
                        name = quayString(Res.string.profiles_add),
                        onClick = onAdd,
                        modifier = Modifier.testTag(ADD_PROFILE_TAG),
                        background = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(48.dp))
                    }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

/**
 * One card of the picker: [face] in a square that reacts to focus like the cards on Home, over [name]. A check marks
 * the one [open], and a star the [default] one, which opens at startup.
 */
@Composable
private fun TvProfileCard(
    name: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    open: Boolean = false,
    default: Boolean = false,
    background: Color = MaterialTheme.colorScheme.primaryContainer,
    face: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    Column(modifier.width(CARD_WIDTH), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TvCardFrame(
            onClick,
            interaction,
            focused,
            // The frame is what takes focus and OK, so it says whose it is; the caption below only shows it.
            Modifier.fillMaxWidth().aspectRatio(1f).semantics {
                contentDescription = name
                if (open) selected = true
            },
        ) {
            Box(Modifier.fillMaxSize().background(background), contentAlignment = Alignment.Center) { face() }
            // Keeps a dark photo's edge apart from the page, as the cards' outline does on the other devices.
            Box(Modifier.matchParentSize().border(1.dp, Color.White.copy(alpha = 0.14f), TvCardShape))
            if (default) {
                TvCardBadge(
                    Icons.Rounded.Star,
                    quayString(Res.string.profiles_default),
                    Modifier.align(Alignment.TopEnd),
                )
            }
            if (open) TvCardBadge(Icons.Rounded.Check, null, Modifier.align(Alignment.BottomEnd))
        }
        Text(
            text = name,
            style = MaterialTheme.typography.titleMedium,
            color = if (focused) colors.onSurface else colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
        )
    }
}

private val CARD_WIDTH = 144.dp

/** A mark on a card's photo. */
@Composable
private fun TvCardBadge(icon: ImageVector, contentDescription: String?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Icon(
        icon,
        contentDescription,
        modifier.padding(10.dp).size(28.dp).background(colors.primary, CircleShape).padding(5.dp),
        tint = colors.onPrimary,
    )
}
