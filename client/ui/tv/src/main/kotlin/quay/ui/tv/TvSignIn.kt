package quay.ui.tv

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jetbrains.compose.resources.StringResource
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.app_name
import quay.ui.resources.pair_approve
import quay.ui.resources.sign_in_back
import quay.ui.resources.tv_loading
import quay.ui.resources.tv_pair_declined
import quay.ui.resources.tv_pair_here
import quay.ui.resources.tv_pair_qr
import quay.ui.resources.tv_pair_signing_in
import quay.ui.resources.tv_pair_starting
import quay.ui.resources.tv_pair_step_app
import quay.ui.resources.tv_pair_step_open
import quay.ui.resources.tv_pair_unreachable
import quay.ui.resources.tv_server
import quay.ui.resources.tv_sign_in_body
import quay.ui.resources.tv_use_server
import quay.ui.shared.pairing.QrCodeImage
import quay.ui.shared.pairing.TvPairing
import quay.ui.shared.pairing.shortAddress

internal const val SIGN_IN_FOCUS = "sign-in"
private const val SERVER_FOCUS = "server"

/**
 * Signs the TV in. [start] opens the server's sign-in page on the TV and finishes sign-in when that page returns.
 * [useServer] makes an address the server the TV signs in to, without signing in yet. [pairing] is the running
 * pairing that lets another device sign the TV in to [server] (null where it can't); it runs, and keeps the session,
 * outside this screen.
 */
interface TvSignIn {
    val instructions: StringResource get() = Res.string.tv_sign_in_body

    fun start(server: String)

    fun useServer(server: String) = Unit

    fun pairing(server: String): TvPairing? = null
}

@Composable
internal fun TvSignInScreen(
    server: String,
    error: String?,
    signIn: TvSignIn,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
) {
    var address by rememberSaveable(server) { mutableStateOf(server.ifBlank { "https://" }) }
    val focus = remember(server) { TvFocusMemory(if (server.isBlank()) SERVER_FOCUS else SIGN_IN_FOCUS) }
    // The code shown is always for the server in use; asking again for the same server keeps the same pairing.
    val pairing = remember(server, signIn) { signIn.pairing(server) }
    Row(
        modifier = modifier.fillMaxSize().padding(horizontal = TvSafeHorizontal * 2, vertical = TvSafeVertical * 2),
        horizontalArrangement = Arrangement.spacedBy(64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(quayString(Res.string.app_name), style = MaterialTheme.typography.displayMedium)
            if (pairing != null) {
                TvPairingPanel(pairing)
            } else {
                Text(
                    quayString(signIn.instructions),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(quayString(Res.string.tv_server), style = MaterialTheme.typography.labelLarge)
            TvTextField(
                value = address,
                onValueChange = { address = it },
                onDone = { signIn.useServer(address) },
                modifier = Modifier.fillMaxWidth().restorableFocus(focus, SERVER_FOCUS),
            )
            if (error != null) {
                Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            if (address.trim().trimEnd('/') != server) {
                // A new address shows its own code once it is in use; signing in below uses it too.
                TvButton(onClick = { signIn.useServer(address) }) { Text(quayString(Res.string.tv_use_server)) }
            }
            TvButton(
                onClick = { signIn.start(address) },
                modifier = Modifier.restorableFocus(focus, SIGN_IN_FOCUS),
            ) { Text(quayString(if (pairing != null) Res.string.tv_pair_here else Res.string.pair_approve)) }
            onBack?.let { TvButton(onClick = it) { Text(quayString(Res.string.sign_in_back)) } }
        }
    }
}

/** The code to approve from a phone and a QR code of the page that approves it. */
@Composable
private fun TvPairingPanel(pairing: TvPairing) {
    val state by pairing.state.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                quayString(Res.string.tv_pair_step_open, state.verificationUrl?.let(::shortAddress) ?: "…"),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                state.code ?: quayString(Res.string.tv_pair_starting),
                style = if (state.code !=
                    null
                ) {
                    MaterialTheme.typography.displaySmall
                } else {
                    MaterialTheme.typography.titleLarge
                },
                fontWeight = FontWeight.Bold,
            )
            Text(
                when {
                    state.signingIn -> quayString(Res.string.tv_pair_signing_in)
                    state.unreachable -> quayString(Res.string.tv_pair_unreachable)
                    state.declined -> quayString(Res.string.tv_pair_declined)
                    else -> quayString(Res.string.tv_pair_step_app)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (state.unreachable) colors.error else colors.onSurfaceVariant,
            )
        }
        val url = state.verificationUrl
        if (url != null && !state.signingIn) {
            QrCodeImage(url, quayString(Res.string.tv_pair_qr), Modifier.size(160.dp))
        }
    }
}

/** A text field that a remote can use: the cursor starts behind [value], where a tap would put it. */
@Composable
private fun TvTextField(
    value: String,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    var edited by remember { mutableStateOf(cursorAtEnd(value)) }
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    BasicTextField(
        value = edited.takeIf { it.text == value } ?: cursorAtEnd(value),
        onValueChange = {
            edited = it
            if (it.text != value) onValueChange(it.text)
        },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.onSurface),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { onDone() }),
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            // Text fields keep arrow keys for the cursor; up and down should still leave the field on a remote.
            .onPreviewKeyEvent { event ->
                val direction = when (event.key) {
                    Key.DirectionDown -> FocusDirection.Down
                    Key.DirectionUp -> FocusDirection.Up
                    else -> return@onPreviewKeyEvent false
                }
                if (event.type == KeyEventType.KeyDown) focusManager.moveFocus(direction)
                true
            }
            .background(colors.surfaceVariant, RoundedCornerShape(10.dp))
            .border(
                BorderStroke(if (focused) 3.dp else 1.dp, if (focused) colors.onSurface else colors.border),
                RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
    )
}

private fun cursorAtEnd(text: String) = TextFieldValue(text, TextRange(text.length))

@Composable
internal fun TvLoadingScreen(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(quayString(Res.string.app_name), style = MaterialTheme.typography.displayMedium)
            Text(
                quayString(Res.string.tv_loading),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
