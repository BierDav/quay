package quay.ui.shared.connect

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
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
