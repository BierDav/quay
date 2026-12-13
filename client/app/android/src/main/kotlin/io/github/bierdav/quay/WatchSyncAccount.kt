package io.github.bierdav.quay

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import quay.api.generated.models.LinkStatus
import java.io.IOException

@Composable
internal fun WatchSyncAccount(auth: PhoneAuth) {
    var status by remember { mutableStateOf<LinkStatus?>(null) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun perform(action: suspend () -> Unit = {}) {
        busy = true
        error = null
        try {
            action()
            status = auth.watchSyncStatus()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            error = failure.message ?: "Watch sync is unavailable."
        } catch (_: Exception) {
            error = "Watch sync is unavailable."
        } finally {
            busy = false
        }
    }

    LaunchedEffect(auth) { perform() }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HorizontalDivider()
        Text("SerienStream (s.to)", style = MaterialTheme.typography.titleMedium)
        val current = status
        when {
            current?.linked == true -> {
                Text(
                    when (current.syncSucceeded) {
                        true -> "Watched episodes synced"
                        false -> "The last sync failed"
                        null -> "Linked · first sync pending"
                    },
                )
                Row {
                    TextButton(onClick = { scope.launch { perform() } }, enabled = !busy) {
                        Text("Refresh status")
                    }
                    TextButton(
                        onClick = { scope.launch { perform { auth.unlinkWatchSyncAccount() } } },
                        enabled = !busy,
                    ) {
                        Text("Unlink")
                    }
                }
            }

            current != null -> WatchSyncLinkForm(
                email = email,
                password = password,
                onEmailChange = { email = it },
                onPasswordChange = { password = it },
                busy = busy,
                onLink = {
                    scope.launch {
                        perform {
                            auth.linkWatchSyncAccount(email, password)
                            email = ""
                            password = ""
                        }
                    }
                },
            )

            busy -> Text("Loading watch sync")

            else -> TextButton(onClick = { scope.launch { perform() } }) { Text("Retry") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        HorizontalDivider()
    }
}

@Composable
private fun WatchSyncLinkForm(
    email: String,
    password: String,
    onEmailChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    busy: Boolean,
    onLink: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Sync watched episodes between this profile and your SerienStream account.")
        OutlinedTextField(
            value = email,
            onValueChange = onEmailChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("SerienStream email") },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        )
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("SerienStream password") },
            singleLine = true,
            enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        Button(onClick = onLink, enabled = !busy && email.isNotBlank() && password.isNotEmpty()) {
            Text(if (busy) "Linking" else "Link account")
        }
    }
}
