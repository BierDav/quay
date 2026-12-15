package io.github.bierdav.quay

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
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import quay.ui.shared.connect.ConnectDeviceList

/**
 * The phone player's Connect card, behind its one Connect button: the profile's Quay devices (picking one
 * moves playback there at the same position), then Google Cast for any other TV or speaker.
 */
@Composable
internal fun PhoneConnectPanel(playback: PhonePlayback, close: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as QuayApplication
    val host by app.connect.host.collectAsStateWithLifecycle()
    host?.connect?.let { connect ->
        val devices by connect.devices.collectAsStateWithLifecycle()
        val online by connect.online.collectAsStateWithLifecycle()
        ConnectDeviceList(
            connect = connect,
            devices = devices,
            online = online,
            contentColor = playerInk,
            onPicked = { device -> if (device.id != connect.identity.id) close() },
        )
    }
    val cast = rememberCastAvailability()
    if (cast.available && (playback.castable || cast.connected)) {
        val tint = if (cast.connected) MaterialTheme.colorScheme.primary else playerInk
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .clickable(role = Role.Button) {
                    close()
                    showCastDialog(context, cast)
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(tint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(if (cast.connected) Icons.Rounded.CastConnected else Icons.Rounded.Cast, null, tint = tint)
            }
            Column(Modifier.weight(1f)) {
                Text("Google Cast", style = MaterialTheme.typography.titleSmall, color = tint)
                Text(
                    cast.deviceName ?: "A TV or speaker with Chromecast",
                    style = MaterialTheme.typography.bodySmall,
                    color = playerInk.copy(alpha = 0.72f),
                )
            }
        }
    }
}
