package quay.ui.shared.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import quay.api.generated.models.LinkStatus
import quay.api.generated.models.WatchSyncLinkInputBody
import quay.ui.resources.Res
import quay.ui.resources.attribution_data
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.QuaySession

@Composable
fun SharedAccountScreen(
    session: QuaySession,
    platform: QuayPlatformBridge,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val powerSync = session.store.powerSync
    val sync by powerSync.currentStatus.asFlow().collectAsStateWithLifecycle(initialValue = powerSync.currentStatus)
    val pauseOnMetered by platform.pauseOnMetered.collectAsStateWithLifecycle()
    Column(
        modifier = modifier.fillMaxSize()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom))
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.widthIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(text = "Account", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(text = session.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = session.server,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = when {
                        sync.connected && sync.hasSynced == true -> "Library synced"
                        sync.connected -> "Syncing library"
                        sync.hasSynced == true -> "Offline · showing your saved library"
                        else -> "Connecting to library"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (platform.supportsDownloads) {
                HorizontalDivider()
                Text(text = "Downloads", style = MaterialTheme.typography.titleMedium)
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
                        Text(text = "Pause downloads on metered networks", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = "Waits for an unmetered connection instead of downloading over cellular " +
                                "or a hotspot.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = pauseOnMetered, onCheckedChange = platform::setPauseOnMetered)
                }
            }
            WatchSyncSection(platform)
            session.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            OutlinedButton(onClick = onSignOut) { Text("Sign out") }
            Text(
                text = stringResource(Res.string.attribution_data),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private class WatchSyncException(message: String) : Exception(message)

private suspend fun QuayPlatformBridge.watchSyncStatus(): LinkStatus = withApi { client ->
    val response = client.auth.getWatchSyncStatus()
    if (!response.success) throw WatchSyncException("Could not load watch sync status.")
    response.body()
}

private suspend fun QuayPlatformBridge.linkWatchSync(email: String, password: String) = withApi { client ->
    val response = client.auth.linkWatchSyncAccount(WatchSyncLinkInputBody(email, password))
    when (response.status) {
        204 -> Unit
        400 -> throw WatchSyncException("SerienStream did not accept the email or password.")
        502 -> throw WatchSyncException("Could not reach SerienStream. Try again later.")
        else -> throw WatchSyncException("Could not link the account.")
    }
}

private suspend fun QuayPlatformBridge.unlinkWatchSync() = withApi { client ->
    val response = client.auth.unlinkWatchSyncAccount()
    if (!response.success) throw WatchSyncException("Could not unlink the account.")
}

@Composable
private fun WatchSyncSection(platform: QuayPlatformBridge) {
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
            status = platform.watchSyncStatus()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: WatchSyncException) {
            error = failure.message
        } catch (_: Exception) {
            error = "Watch sync is unavailable."
        } finally {
            busy = false
        }
    }

    LaunchedEffect(platform) { perform() }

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
                    TextButton(onClick = { scope.launch { perform() } }, enabled = !busy) { Text("Refresh status") }
                    TextButton(onClick = { scope.launch { perform { platform.unlinkWatchSync() } } }, enabled = !busy) {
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
                            platform.linkWatchSync(email, password)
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
