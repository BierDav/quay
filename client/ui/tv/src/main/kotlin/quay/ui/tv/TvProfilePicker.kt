package quay.ui.tv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Text
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.profiles_add
import quay.ui.resources.profiles_body
import quay.ui.resources.profiles_title
import quay.ui.shared.screens.ADD_PROFILE_TAG
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.profileTileTag

/** "Who's watching?" on the TV: a button for each profile signed in on it, the first focused, and one to add one. */
@Composable
internal fun TvProfilePicker(
    profiles: List<ProfileChoice>,
    error: String?,
    actions: TvProfiles,
    modifier: Modifier = Modifier,
) {
    val first = remember { FocusRequester() }
    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = TvSafeHorizontal * 2, vertical = TvSafeVertical * 2),
        verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(quayString(Res.string.profiles_title), style = MaterialTheme.typography.displaySmall)
        Text(
            quayString(Res.string.profiles_body),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            profiles.forEachIndexed { index, profile ->
                val focus = if (index == 0) Modifier.focusRequester(first) else Modifier
                Button(
                    onClick = { actions.pick(profile) },
                    modifier = focus.testTag(profileTileTag(profile)),
                ) { Text(profile.name) }
            }
            OutlinedButton(onClick = actions::add, modifier = Modifier.testTag(ADD_PROFILE_TAG)) {
                Text(quayString(Res.string.profiles_add))
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    LaunchedEffect(profiles) { if (profiles.isNotEmpty()) runCatching { first.requestFocus() } }
}
