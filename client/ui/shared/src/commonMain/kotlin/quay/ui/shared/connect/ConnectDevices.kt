package quay.ui.shared.connect

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import quay.api.generated.models.ConnectDevice
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_idle
import quay.ui.resources.connect_no_devices
import quay.ui.resources.connect_offline
import quay.ui.resources.connect_paused
import quay.ui.resources.connect_this_device

/** The icon for a kind of device. */
fun ConnectDevice.Kind.icon(): ImageVector = when (this) {
    ConnectDevice.Kind.TV -> Icons.Rounded.Tv
    ConnectDevice.Kind.PHONE -> Icons.Rounded.PhoneAndroid
    ConnectDevice.Kind.DESKTOP -> Icons.Rounded.LaptopMac
    ConnectDevice.Kind.WEB -> Icons.Rounded.Language
}

/** `1:02:03` or `2:03`. */
fun formatPlaybackTime(seconds: Double): String {
    val total = seconds.coerceAtLeast(0.0).toLong()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    val ss = s.toString().padStart(2, '0')
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$ss" else "$m:$ss"
}

/**
 * The profile's devices to pick from, the active one marked. Picking one makes it active, which moves whatever
 * plays to it ([QuayConnect.activate]); [onPick] follows, e.g. to close the panel. [contentColor] is the ink of
 * the surface the list sits on; secondary lines are a step quieter, never so faint that they fail WCAG's 4.5:1,
 * even on the players' card over a bright frame.
 */
@Composable
fun ConnectDeviceList(
    connect: QuayConnect,
    devices: List<ConnectDevice>,
    online: Boolean,
    modifier: Modifier = Modifier,
    contentColor: Color = LocalContentColor.current,
    onPick: (ConnectDevice) -> Unit = {},
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!online) {
            Text(
                quayString(Res.string.connect_offline),
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor.copy(alpha = SECONDARY_ALPHA),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        val playable = devices.filter { it.canPlay }
        for (device in playable) {
            ConnectDeviceRow(
                connect = connect,
                device = device,
                isThis = device.id == connect.identity.id,
                contentColor = contentColor,
                onClick = {
                    if (!device.active) connect.activate(device)
                    onPick(device)
                },
            )
        }
        if (online && playable.none { it.id != connect.identity.id }) {
            Text(
                quayString(Res.string.connect_no_devices),
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor.copy(alpha = SECONDARY_ALPHA),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun ConnectDeviceRow(
    connect: QuayConnect,
    device: ConnectDevice,
    isThis: Boolean,
    contentColor: Color,
    onClick: () -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    val status = deviceStatus(connect, device, isThis)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(if (device.active) accent.copy(alpha = ACTIVE_ALPHA) else Color.Transparent)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { selected = device.active }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier.size(40.dp).clip(CircleShape).background(contentColor.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(device.kind.icon(), contentDescription = null, tint = contentColor)
        }
        Column(Modifier.weight(1f)) {
            Text(
                device.name,
                style = MaterialTheme.typography.titleSmall,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor.copy(alpha = SECONDARY_ALPHA),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (device.active) Icon(Icons.Rounded.Check, contentDescription = null, tint = accent)
    }
}

/** What [device] does now, for its row or menu item: what it plays (and whether paused), or that it is idle. */
@Composable
internal fun deviceStatus(connect: QuayConnect, device: ConnectDevice, isThis: Boolean): String {
    val remote = connect.remoteOf(device)
    val status = when {
        remote != null -> buildString {
            append(remote.playback.title)
            remote.playback.subtitle?.let { append(" · ").append(it) }
            if (remote.paused) append(" · ").append(quayString(Res.string.connect_paused))
        }

        isThis -> quayString(Res.string.connect_this_device)

        else -> quayString(Res.string.connect_idle)
    }
    return if (isThis && remote != null) "${quayString(Res.string.connect_this_device)} · $status" else status
}

/** Why the list has no other device: still connecting, or nothing else is online. */
@Composable
internal fun connectEmptyMessage(online: Boolean): String =
    quayString(if (online) Res.string.connect_no_devices else Res.string.connect_offline)

/** How strongly the active device's row is tinted: enough to see, not so much that its text fades. */
private const val ACTIVE_ALPHA = 0.10f

/** The status lines under each device's name. */
private const val SECONDARY_ALPHA = 0.85f
