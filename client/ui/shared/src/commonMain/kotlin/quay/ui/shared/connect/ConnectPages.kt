package quay.ui.shared.connect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_back
import quay.ui.resources.connect_devices
import quay.ui.resources.connect_this_device
import quay.ui.resources.connect_volume
import quay.ui.resources.connect_watch_on

/**
 * The open bar's first page while [playing] plays: its device's volume when it reports one, set as the slider moves
 * ([QuayConnect.setVolume]), and the device it plays on, whose row leads to the devices ([onDevices]).
 */
@Composable
internal fun BarMainPage(
    connect: QuayConnect,
    playing: RemotePlayback,
    bar: BarState,
    look: ConnectLook,
    onDevices: () -> Unit,
) {
    // The device as it stands now: the list has the volume it last reported.
    val device = bar.devices.firstOrNull { it.id == playing.device.id } ?: playing.device
    Column(Modifier.fillMaxWidth().testTag(MAIN_PAGE_TAG)) {
        // Only a device that says how loud it plays takes a level: a TV reached over AirPlay keeps its own.
        connect.volumeOf(device)?.let { level ->
            VolumeRow(level = level, look = look, onLevel = { connect.setVolume(device, it) })
        }
        BarRow(
            onClick = onDevices,
            label = quayString(Res.string.connect_devices),
            modifier = Modifier.testTag(DEVICES_ROW_TAG),
        ) {
            Icon(device.kind.icon(), contentDescription = null)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    quayString(Res.string.connect_watch_on),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    if (device.id == connect.identity.id) quayString(Res.string.connect_this_device) else device.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = look.tint.accent)
        }
    }
}

/** The volume: a speaker that shows how loud, and a slider in the show's accent. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun VolumeRow(level: Double, look: ConnectLook, onLevel: (Double) -> Unit) {
    val label = quayString(Res.string.connect_volume)
    Row(
        Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val icon = when {
            level <= 0.0 -> Icons.AutoMirrored.Rounded.VolumeOff
            level < LOUD -> Icons.AutoMirrored.Rounded.VolumeDown
            else -> Icons.AutoMirrored.Rounded.VolumeUp
        }
        Icon(icon, contentDescription = null)
        Slider(
            value = level.toFloat(),
            onValueChange = { onLevel(it.toDouble()) },
            colors = SliderDefaults.colors(
                thumbColor = look.tint.accent,
                activeTrackColor = look.tint.accent,
                inactiveTrackColor = look.tint.progress,
            ),
            modifier = Modifier.weight(1f).semantics { contentDescription = label }.testTag(VOLUME_TAG),
        )
    }
}

/** The devices page's top: back to the first page, and what the page lists. */
@Composable
internal fun BarPageHeader(look: ConnectLook, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.testTag(PAGE_BACK_TAG)) {
            Icon(
                Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = quayString(Res.string.connect_back),
                tint = look.tint.accent,
            )
        }
        Text(quayString(Res.string.connect_devices), style = MaterialTheme.typography.titleSmall)
    }
}

/** A row of the open bar that leads somewhere: the whole row is the button. */
@Composable
private fun BarRow(
    onClick: () -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT).clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

private val ROW_HEIGHT = 56.dp

/** From here up the speaker shows its loudest. */
private const val LOUD = 0.5

internal const val MAIN_PAGE_TAG = "connect-main-page"
internal const val DEVICES_ROW_TAG = "connect-devices-row"
internal const val VOLUME_TAG = "connect-volume"
internal const val PAGE_BACK_TAG = "connect-page-back"
