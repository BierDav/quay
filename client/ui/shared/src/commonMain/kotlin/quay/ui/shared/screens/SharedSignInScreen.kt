package quay.ui.shared.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.quay_mark
import quay.ui.resources.sign_in_back
import quay.ui.resources.sign_in_body
import quay.ui.resources.sign_in_continue
import quay.ui.resources.sign_in_open_failed
import quay.ui.resources.sign_in_server
import quay.ui.resources.sign_in_title
import quay.ui.resources.sign_in_waiting
import quay.ui.shared.tv.tvRingShape
import quay.ui.shared.tv.tvSnapScroll

/**
 * Server address entry plus browser-based OpenID Connect sign-in. [onSignIn] opens the browser; the screen
 * shows progress while it runs and while [waitingForBrowser] is true. The browser app signs in to the server it
 * was loaded from, so it hides the address field ([serverEditable] false). [notice] says what signing in is for,
 * such as a TV waiting to be approved. [onBack], when other profiles are signed in here, goes back to pick one of
 * them instead of adding this one.
 */
@Composable
fun SharedSignInScreen(
    server: String,
    error: String?,
    onSignIn: suspend (String) -> Unit,
    modifier: Modifier = Modifier,
    waitingForBrowser: Boolean = false,
    serverEditable: Boolean = true,
    notice: String? = null,
    onBack: (() -> Unit)? = null,
) {
    var input by rememberSaveable(server) { mutableStateOf(server) }
    var busy by remember { mutableStateOf(false) }
    var launchError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val working = busy || waitingForBrowser
    val openFailed = quayString(Res.string.sign_in_open_failed)
    val begin = {
        scope.launch {
            busy = true
            launchError = null
            try {
                onSignIn(input)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                launchError = openFailed
            } finally {
                busy = false
            }
        }
        Unit
    }

    Surface(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
            contentAlignment = Alignment.Center,
        ) {
            val scroll = rememberScrollState()
            Column(
                modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth()
                    .tvSnapScroll(scroll, Orientation.Vertical).verticalScroll(scroll).padding(32.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Image(
                    painterResource(Res.drawable.quay_mark),
                    contentDescription = null,
                    modifier = Modifier.size(56.dp),
                )
                Text(
                    quayString(Res.string.sign_in_title),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = quayString(Res.string.sign_in_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (serverEditable) {
                    ServerAddressField(input, enabled = !working, onValueChange = { input = it }, onGo = {
                        if (input.isNotBlank() && !working) begin()
                    })
                }
                notice?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                (launchError ?: error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Button(
                    enabled = input.isNotBlank() && !working,
                    onClick = begin,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    if (working) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text(quayString(Res.string.sign_in_waiting))
                        }
                    } else {
                        Text(quayString(Res.string.sign_in_continue))
                    }
                }
                onBack?.let {
                    TextButton(onClick = it, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(quayString(Res.string.sign_in_back))
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerAddressField(value: String, enabled: Boolean, onValueChange: (String) -> Unit, onGo: () -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth().tvRingShape(FieldCorner),
        label = { Text(quayString(Res.string.sign_in_server)) },
        placeholder = { Text("https://") },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { onGo() }),
    )
}

/** The corners of Material's outlined text field, which its label sits on: a TV remote's ring goes around both. */
internal val FieldCorner = 4.dp
