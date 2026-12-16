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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_cast_header

/**
 * A receiver outside Quay Connect that this device can send its video to: a Chromecast, say. [detail] is the line
 * under its [name] (what kind of receiver it is, or that it is connecting); [selected] while this device casts to it.
 */
@Immutable
class CastTarget(
    val id: String,
    val name: String,
    val detail: String,
    val icon: ImageVector,
    val selected: Boolean = false,
)

/**
 * The receivers a platform can cast to besides the profile's Quay devices; the open bar lists them in a section of
 * their own below those. [targets] is composed only while the bar lists devices, so a platform looks for receivers
 * for just as long; where there is nothing to cast to it gives none, and the section goes. [pick] connects to a
 * target or, for the [CastTarget.selected] one, shows its controls (to stop casting, say).
 */
@Stable
interface ConnectCastTargets {
    @Composable
    fun targets(): List<CastTarget>

    fun pick(target: CastTarget)

    /** Whether this device casts now; composed for as long as the bar is, so it follows sessions while it is shut. */
    @Composable
    fun casting(): Boolean
}

/**
 * While this device casts, it is the one to watch on, so what plays next starts here and goes on to the receiver;
 * once it stops casting, the device remembered before comes back. Only a session the platform confirms counts: a
 * pick alone changes nothing, since its picker may yet be dismissed.
 */
@Composable
internal fun CastWatch(connect: QuayConnect, cast: ConnectCastTargets) {
    val casting = cast.casting()
    val before = remember { mutableStateOf<QuayConnect.Remembered?>(null) }
    LaunchedEffect(casting) {
        val held = before.value
        if (casting && held == null) {
            before.value = connect.watchHere()
        } else if (!casting && held != null) {
            connect.rememberAgain(held)
            before.value = null
        }
    }
}

/**
 * The open bar's cast section: a header, then each of [cast]'s targets as the Quay devices above are shown, the
 * one this device casts to with its check. Picking one is [ConnectCastTargets.pick]; [onPick] follows. Nothing
 * shows while there are no targets.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ConnectCastMenu(
    cast: ConnectCastTargets,
    onPick: (CastTarget) -> Unit,
    modifier: Modifier = Modifier,
    colors: SelectableMenuItemColors = MenuDefaults.selectableItemColors(),
    staggerFrom: Int = 0,
) {
    val targets = cast.targets()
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
                onClick = {
                    cast.pick(target)
                    onPick(target)
                },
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
