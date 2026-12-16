package quay.ui.shared.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.pair_another
import quay.ui.resources.pair_approve
import quay.ui.resources.pair_approved
import quay.ui.resources.pair_cancel
import quay.ui.resources.pair_code_label
import quay.ui.resources.pair_confirm_body
import quay.ui.resources.pair_confirm_title
import quay.ui.resources.pair_continue
import quay.ui.resources.pair_declined
import quay.ui.resources.pair_done
import quay.ui.resources.pair_tv_body
import quay.ui.resources.pair_tv_title
import quay.ui.shared.QuayPlatformBridge

/**
 * Account's "Sign in a TV": type the code a TV shows, check which TV it is and sign it in to [profileName]'s
 * account.
 */
@Composable
fun SignInTvSection(platform: QuayPlatformBridge, profileName: String, modifier: Modifier = Modifier) {
    val approval = remember(platform) { PairingApproval(QuayPairingApprovalApi(platform)) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HorizontalDivider()
        Text(quayString(Res.string.pair_tv_title), style = MaterialTheme.typography.titleMedium)
        PairingApprovalContent(
            approval,
            profileName,
            onFinish = approval::reset,
            finishLabel = Res.string.pair_another,
        )
    }
}

/**
 * "Sign in on your TV?" over the app, for the address a TV's QR code opens (`/pair?code=…`): it looks [code] up at
 * once and asks to approve it. Closing it after the question declines the TV.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingApprovalDialog(
    platform: QuayPlatformBridge,
    profileName: String,
    code: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val approval = remember(platform, code) { PairingApproval(QuayPairingApprovalApi(platform), code) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(approval) { approval.lookUp() }
    val state by approval.state.collectAsStateWithLifecycle()
    BasicAlertDialog(onDismissRequest = {
        if (state is PairingApprovalState.Confirming) scope.launch { approval.decline() }
        onDismiss()
    }) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = modifier.widthIn(max = 420.dp),
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Icon(
                    Icons.Rounded.Tv,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
                Text(
                    quayString(Res.string.pair_confirm_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
                PairingApprovalContent(
                    approval,
                    profileName,
                    onFinish = onDismiss,
                    finishLabel = Res.string.pair_done,
                    onCancel = onDismiss,
                )
            }
        }
    }
}

/** The steps of [approval]: the code field, the question, or how it ended with [finishLabel] to move on. */
@Composable
internal fun PairingApprovalContent(
    approval: PairingApproval,
    profileName: String,
    onFinish: () -> Unit,
    finishLabel: StringResource,
    modifier: Modifier = Modifier,
    onCancel: (() -> Unit)? = null,
) {
    val state by approval.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (val current = state) {
            is PairingApprovalState.Entering -> EnterCode(
                current,
                onType = approval::type,
                onLookUp = { scope.launch { approval.lookUp() } },
                onCancel = onCancel,
            )

            is PairingApprovalState.Confirming -> ConfirmTv(
                current,
                profileName,
                onApprove = { scope.launch { approval.approve() } },
                onDecline = { scope.launch { approval.decline() } },
            )

            is PairingApprovalState.Done -> Finished(current, finishLabel, onFinish)
        }
    }
}

@Composable
private fun ColumnScope.EnterCode(
    state: PairingApprovalState.Entering,
    onType: (String) -> Unit,
    onLookUp: () -> Unit,
    onCancel: (() -> Unit)?,
) {
    Text(
        quayString(Res.string.pair_tv_body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = state.code,
        onValueChange = onType,
        label = { Text(quayString(Res.string.pair_code_label)) },
        placeholder = { Text("XXXX-XXXX") },
        singleLine = true,
        enabled = !state.busy,
        isError = state.error != null,
        textStyle = MaterialTheme.typography.titleLarge.copy(letterSpacing = 2.sp),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Characters,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Ascii,
            imeAction = ImeAction.Go,
        ),
        keyboardActions = KeyboardActions(onGo = { onLookUp() }),
        modifier = Modifier.fillMaxWidth(),
    )
    state.error?.let { Text(quayString(it), color = MaterialTheme.colorScheme.error) }
    // In a dialog the buttons sit at its end, as Material's do; in Account under the field.
    val alignment = if (onCancel != null) Alignment.End else Alignment.Start
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp, alignment), modifier = Modifier.fillMaxWidth()) {
        onCancel?.let { TextButton(onClick = it) { Text(quayString(Res.string.pair_cancel)) } }
        Button(onClick = onLookUp, enabled = !state.busy && isCompletePairingCode(state.code)) {
            Busy(state.busy)
            Text(quayString(Res.string.pair_continue))
        }
    }
}

@Composable
private fun ColumnScope.ConfirmTv(
    state: PairingApprovalState.Confirming,
    profileName: String,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Tv, contentDescription = null, modifier = Modifier.size(32.dp))
            Column {
                Text(state.request.deviceName, style = MaterialTheme.typography.titleMedium)
                Text(
                    state.request.code,
                    style = MaterialTheme.typography.headlineSmall.copy(letterSpacing = 2.sp),
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
    Text(
        quayString(Res.string.pair_confirm_body, state.request.deviceName, profileName),
        style = MaterialTheme.typography.bodyMedium,
    )
    state.error?.let { Text(quayString(it), color = MaterialTheme.colorScheme.error) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), modifier = Modifier.fillMaxWidth()) {
        TextButton(onClick = onDecline, enabled = !state.busy) { Text(quayString(Res.string.pair_cancel)) }
        Button(onClick = onApprove, enabled = !state.busy) {
            Busy(state.busy)
            Text(quayString(Res.string.pair_approve))
        }
    }
}

@Composable
private fun ColumnScope.Finished(state: PairingApprovalState.Done, finishLabel: StringResource, onFinish: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (state.approved) {
            Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        }
        Text(
            quayString(
                if (state.approved) Res.string.pair_approved else Res.string.pair_declined,
                state.request.deviceName,
            ),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
    }
    Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
        TextButton(onClick = onFinish) { Text(quayString(finishLabel)) }
    }
}

@Composable
private fun Busy(busy: Boolean) {
    if (busy) {
        CircularProgressIndicator(
            modifier = Modifier.padding(end = 10.dp).size(16.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
}
