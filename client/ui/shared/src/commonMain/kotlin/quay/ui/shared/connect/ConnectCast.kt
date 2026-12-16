package quay.ui.shared.connect

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.SelectableMenuItemColors
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import quay.api.generated.models.ConnectCastReceiver
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_cast_header

/**
 * A receiver outside Quay Connect that this device can send its video to: a Chromecast, say. [detail] is the line
 * under its [name] (what kind of receiver it is, or that it is connecting); [selected] while this device casts to it.
 * [kind] says which of the receivers other devices share ([ConnectCastTargets.shared]) it is, by [id], so the list
 * shows a receiver once even when another device reaches it too.
 */
@Immutable
class CastTarget(
    val id: String,
    val name: String,
    val detail: String,
    val icon: ImageVector,
    val selected: Boolean = false,
    val kind: ConnectCastReceiver.Kind? = null,
)

/** The receivers this device offers the profile's other devices ([receivers]), and the one it casts to now. */
@Immutable
data class SharedReceivers(val receivers: List<ConnectCastReceiver> = emptyList(), val casting: String? = null)

/**
 * The receivers a platform can cast to besides the profile's Quay devices; the open bar lists them in a section of
 * their own below those. [targets] is composed only while the bar lists devices, so a platform looks for receivers
 * for just as long; where there is nothing to cast to it gives none, and the section goes. [pick] connects to a
 * target or, for the [CastTarget.selected] one, shows its controls (to stop casting, say).
 *
 * A platform that can also cast for another device's pick lists what it reaches in [shared], which Quay Connect
 * passes on to the profile's other devices, and connects to one of them in [castTo] when such a pick arrives.
 */
@Stable
interface ConnectCastTargets {
    @Composable
    fun targets(): List<CastTarget>

    fun pick(target: CastTarget)

    /** Whether this device casts now; composed for as long as the bar is, so it follows sessions while it is shut. */
    @Composable
    fun casting(): Boolean

    /**
     * What this device reaches for the profile's other devices to cast to through it; composed for as long as the
     * bar is. None by default: a platform that cannot connect to a receiver unasked ([castTo]) offers nothing.
     */
    @Composable
    fun shared(): SharedReceivers = SharedReceivers()

    /**
     * Connects to the [shared] receiver [receiverId] because another device picked it; [playsNext] when a video
     * follows at once (it then opens here and goes on to the receiver). False when it cannot.
     */
    fun castTo(receiverId: String, playsNext: Boolean): Boolean = false
}

/**
 * Tells [connect] whether this device casts ([QuayConnect.castingHere]), as the platform's session goes, and what it
 * reaches for the profile's other devices ([QuayConnect.shareReceivers]); casts for their picks while composed.
 */
@Composable
internal fun CastWatch(connect: QuayConnect, cast: ConnectCastTargets) {
    val casting = cast.casting()
    LaunchedEffect(connect, casting) { connect.casting(casting) }
    val shared = cast.shared()
    LaunchedEffect(connect, shared) { connect.shareReceivers(shared) }
    DisposableEffect(connect, cast) {
        connect.cast = cast
        onDispose { if (connect.cast === cast) connect.cast = null }
    }
}

/**
 * The cast section of the device list ([ConnectPickList]): a header, then each of [targets] as the Quay devices above
 * are shown, the one cast to with its check. Picking one is [pick]. Nothing shows while there are no targets.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ConnectCastMenu(
    targets: List<CastTarget>,
    pick: (CastTarget) -> Unit,
    modifier: Modifier = Modifier,
    colors: SelectableMenuItemColors = MenuDefaults.selectableItemColors(),
    staggerFrom: Int = 0,
) {
    if (targets.isEmpty()) return
    val motion = MaterialTheme.motionScheme
    Column(modifier.testTag(CAST_TAG)) {
        Text(
            quayString(Res.string.connect_cast_header),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp)
                .semantics { heading() },
        )
        targets.forEachIndexed { index, target ->
            val appear = rememberArrival(staggerFrom + index)
            SelectableDropdownMenuItem(
                selected = target.selected,
                onClick = { pick(target) },
                text = { Text(target.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingText = { Text(target.detail, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                shapes = MenuDefaults.itemShape(index, targets.size),
                colors = colors,
                leadingIcon = { Icon(target.icon, contentDescription = null) },
                selectedLeadingIcon = { Icon(target.icon, contentDescription = null) },
                trailingContent = {
                    AnimatedVisibility(
                        visible = target.selected,
                        enter = scaleIn(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
                        exit = scaleOut(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                    ) { Icon(Icons.Rounded.Check, contentDescription = null) }
                },
                modifier = Modifier.staggered { appear.value },
            )
        }
    }
}

internal const val CAST_TAG = "connect-cast"
