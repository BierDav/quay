package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.profiles_add
import quay.ui.resources.profiles_body
import quay.ui.resources.profiles_default
import quay.ui.resources.profiles_title
import quay.ui.resources.settings_title
import quay.ui.shared.pagePadding
import quay.ui.shared.tv.tvInitialFocus
import quay.ui.shared.tv.tvRow
import quay.ui.shared.tv.tvSnapScroll

/** The tag of [profile]'s tile in [SharedProfilePickerScreen]. */
fun profileTileTag(profile: ProfileChoice): String = "profile-${profile.server}-${profile.id}"

/** The tag of the picker's tile that signs in another profile. */
const val ADD_PROFILE_TAG = "profile-add"

/**
 * "Who's watching?": the profiles signed in on this device, each opened with [onPick], and [onAdd] to sign in another
 * one. Each profile keeps its own session, so picking one opens only that profile's library, progress and devices.
 * [open] is the one open now, if any, which wears a check; the one that opens at startup
 * wears a star. [onSettings] opens the settings, where profiles are managed.
 */
@Composable
fun SharedProfilePickerScreen(
    profiles: List<ProfileChoice>,
    onPick: (ProfileChoice) -> Unit,
    onAdd: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    error: String? = null,
    open: ProfileChoice? = null,
) {
    Surface(modifier = modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().padding(pagePadding()), contentAlignment = Alignment.Center) {
            val scroll = rememberScrollState()
            Column(
                modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()
                    .tvSnapScroll(scroll, Orientation.Vertical).verticalScroll(scroll)
                    .padding(horizontal = 24.dp, vertical = 72.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    quayString(Res.string.profiles_title),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    quayString(Res.string.profiles_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                FlowRow(
                    modifier = Modifier.padding(top = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    profiles.forEach { profile ->
                        ProfileTile(
                            name = profile.name,
                            onClick = { onPick(profile) },
                            modifier = Modifier.testTag(profileTileTag(profile))
                                .then(
                                    if (profile ==
                                        open
                                    ) {
                                        Modifier.tvInitialFocus().semantics { selected = true }
                                    } else {
                                        Modifier
                                    },
                                ),
                            badge = {
                                if (profile.default) {
                                    TileBadge(
                                        Icons.Rounded.Star,
                                        quayString(Res.string.profiles_default),
                                        Modifier.align(Alignment.TopEnd),
                                    )
                                }
                                if (profile == open) {
                                    TileBadge(Icons.Rounded.Check, null, Modifier.align(Alignment.BottomEnd))
                                }
                            },
                        ) {
                            ProfilePhoto(profile, Modifier.fillMaxSize()) { initial ->
                                Text(
                                    initial,
                                    style = MaterialTheme.typography.displayMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                    }
                    ProfileTile(
                        name = quayString(Res.string.profiles_add),
                        onClick = onAdd,
                        modifier = Modifier.testTag(ADD_PROFILE_TAG),
                        background = MaterialTheme.colorScheme.surfaceContainerHighest,
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(48.dp))
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
            }
            // After the tiles, so it stays on top of them as they scroll.
            FilledTonalIconButton(onSettings, Modifier.align(Alignment.TopEnd).padding(16.dp).tvRow()) {
                Icon(Icons.Rounded.Settings, contentDescription = quayString(Res.string.settings_title))
            }
        }
    }
}

/** A mark on a profile's photo: the one open now, or the one that opens at startup. */
@Composable
private fun TileBadge(icon: ImageVector, contentDescription: String?, modifier: Modifier = Modifier) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(10.dp).size(28.dp),
    ) {
        Icon(icon, contentDescription, Modifier.padding(5.dp))
    }
}

/** One tile of the picker: [face] in a rounded square over [name], which moves like the media cards on Home. */
@Composable
private fun ProfileTile(
    name: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    background: Color = MaterialTheme.colorScheme.primaryContainer,
    badge: @Composable BoxScope.() -> Unit = {},
    face: @Composable () -> Unit,
) {
    val motion = rememberCardMotion()
    MediaCard(motion, onClick, menu = null, modifier = modifier.width(TILE_WIDTH)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CardArtwork(motion, cornerRadius = 20.dp, modifier = Modifier.fillMaxWidth().aspectRatio(1f)) {
                Box(
                    Modifier.fillMaxSize().cardArtworkZoom(motion).background(background),
                    contentAlignment = Alignment.Center,
                ) { face() }
                badge()
            }
            CardText(
                text = name,
                motion = motion,
                style = MaterialTheme.typography.titleMedium.copy(textAlign = TextAlign.Center),
                restColor = MaterialTheme.colorScheme.onSurface,
                liftColor = Color.White,
                maxLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** Two fit side by side on a 360 dp phone. */
private val TILE_WIDTH = 144.dp
