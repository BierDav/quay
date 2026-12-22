package quay.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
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
import quay.ui.resources.profiles_title
import quay.ui.shared.screens.ADD_PROFILE_TAG
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.ProfilePhoto
import quay.ui.shared.screens.profileTileTag

/** "Who's watching?" on the TV: a card for each profile signed in on it, the first focused, and one to add one. */
@Composable
internal fun TvProfilePicker(
    profiles: List<ProfileChoice>,
    error: String?,
    actions: TvProfiles,
    modifier: Modifier = Modifier,
) {
    val first = remember { FocusRequester() }
    Column(
        modifier = modifier.fillMaxSize().padding(vertical = TvSafeVertical),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(quayString(Res.string.profiles_title), style = MaterialTheme.typography.displaySmall)
        Text(
            quayString(Res.string.profiles_body),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            // The padding scrolls along, so a focused card at either end has room to grow.
            modifier = Modifier.horizontalScroll(rememberScrollState())
                .padding(horizontal = TvSafeHorizontal, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            profiles.forEachIndexed { index, profile ->
                val focus = if (index == 0) Modifier.focusRequester(first) else Modifier
                TvProfileCard(
                    name = profile.name,
                    onClick = { actions.pick(profile) },
                    modifier = focus.testTag(profileTileTag(profile)),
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
            TvProfileCard(
                name = quayString(Res.string.profiles_add),
                onClick = actions::add,
                modifier = Modifier.testTag(ADD_PROFILE_TAG),
                background = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(48.dp))
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    // Only when who is signed in changes: a photo that arrives late must not take focus back to the first one.
    LaunchedEffect(profiles.map(::profileTileTag)) {
        if (profiles.isNotEmpty()) runCatching { first.requestFocus() }
    }
}

/** One card of the picker: [face] in a square that reacts to focus like the cards on Home, over [name]. */
@Composable
private fun TvProfileCard(
    name: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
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
            Modifier.fillMaxWidth().aspectRatio(1f).semantics { contentDescription = name },
        ) {
            Box(Modifier.fillMaxSize().background(background), contentAlignment = Alignment.Center) { face() }
            // Keeps a dark photo's edge apart from the page, as the cards' outline does on the other devices.
            Box(Modifier.matchParentSize().border(1.dp, Color.White.copy(alpha = 0.14f), TvCardShape))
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
