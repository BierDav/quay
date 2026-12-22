package quay.ui.shared.connect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Airplay
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import quay.api.generated.models.ConnectCastReceiver
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.ConnectPairing
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_pair_body
import quay.ui.resources.connect_pair_cancel
import quay.ui.resources.connect_pair_confirm
import quay.ui.resources.connect_pair_label
import quay.ui.resources.connect_pair_title
import quay.ui.resources.connect_pair_wrong

/** A receiver that waits for the code it shows, and the device that reaches it and waits with it. */
internal class WaitingPairing(val device: ConnectDevice, val receiver: ConnectCastReceiver, val pairing: ConnectPairing)

/**
 * The receiver that waits for its code on this device's behalf ([self]): one that another device (or this one) reaches
 * and that this device picked, as an AirPlay TV the first time. Null while none does.
 */
internal fun waitingPairing(self: String, devices: List<ConnectDevice>): WaitingPairing? =
    devices.firstNotNullOfOrNull { device ->
        val pairing = device.pairing?.takeIf { it.`for` == self } ?: return@firstNotNullOfOrNull null
        device.receivers?.firstOrNull { it.id == pairing.receiverId }?.let { WaitingPairing(device, it, pairing) }
    }

/**
 * Asks for the code a receiver shows while the device that reaches it waits for it on this device's behalf
 * ([waitingPairing]): picked through the Mac, an AirPlay TV shows a code the first time, and whoever picked it types it
 * here. The code goes to that device ([QuayConnect.pair]); a wrong one empties the field for the new code the receiver
 * then shows. Cancel gives up. The dialog goes once the device stops waiting.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectPairingPrompt(connect: QuayConnect, devices: List<ConnectDevice>) {
    val waiting = waitingPairing(connect.identity.id, devices) ?: return
    val device = waiting.device
    val receiver = waiting.receiver
    val failed = waiting.pairing.failed == true
    val key = device.id to receiver.id
    var code by remember(key) { mutableStateOf("") }
    var busy by remember(key) { mutableStateOf(false) }
    var gaveUp by remember(key) { mutableStateOf(false) }
    // A wrong code: the receiver shows a new one, to be typed afresh.
    LaunchedEffect(key, failed, waiting.pairing.attempt) {
        if (failed) {
            busy = false
            code = ""
        }
    }
    if (gaveUp) return
    val cancel = {
        gaveUp = true
        connect.pair(device, receiver.id, null)
    }
    val send = {
        if (isPairingCode(code) && !busy) {
            busy = true
            connect.pair(device, receiver.id, code)
        }
    }
    BasicAlertDialog(onDismissRequest = cancel, modifier = Modifier.testTag(PAIRING_TAG)) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier.widthIn(max = 420.dp),
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Icon(
                    if (receiver.kind ==
                        ConnectCastReceiver.Kind.AIRPLAY
                    ) {
                        Icons.Rounded.Airplay
                    } else {
                        Icons.Rounded.Cast
                    },
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
                Text(
                    quayString(Res.string.connect_pair_title, receiver.name),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
                Text(
                    quayString(Res.string.connect_pair_body, receiver.name, device.name),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { typed -> code = typed.filter(::isCodeDigit).take(MAX_CODE) },
                    label = { Text(quayString(Res.string.connect_pair_label)) },
                    singleLine = true,
                    enabled = !busy,
                    isError = failed && !busy,
                    supportingText = if (failed && !busy) {
                        { Text(quayString(Res.string.connect_pair_wrong, receiver.name)) }
                    } else {
                        null
                    },
                    textStyle = MaterialTheme.typography.titleLarge.copy(letterSpacing = 4.sp),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { send() }),
                    modifier = Modifier.fillMaxWidth().testTag(PAIRING_CODE_TAG),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    TextButton(onClick = cancel) { Text(quayString(Res.string.connect_pair_cancel)) }
                    Button(onClick = send, enabled = !busy && isPairingCode(code)) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.padding(end = 8.dp).size(16.dp), strokeWidth = 2.dp)
                        }
                        Text(quayString(Res.string.connect_pair_confirm))
                    }
                }
            }
        }
    }
}

/** Whether [code] could be what a receiver shows: AirPlay shows four digits. */
internal fun isPairingCode(code: String): Boolean = code.length in MIN_CODE..MAX_CODE && code.all(::isCodeDigit)

/** A digit as a receiver shows it, and as the server takes it: 0 to 9, not another script's digits. */
private fun isCodeDigit(c: Char): Boolean = c in '0'..'9'

private const val MIN_CODE = 4
private const val MAX_CODE = 8

internal const val PAIRING_TAG = "connect-pairing"
internal const val PAIRING_CODE_TAG = "connect-pairing-code"
