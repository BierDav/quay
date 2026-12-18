package quay.ui.shared.screens

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import quay.api.generated.models.LinkStatus
import quay.api.generated.models.WatchSyncLinkInputBody
import quay.ui.i18n.LanguageMapping
import quay.ui.i18n.LocalLanguageSettings
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.account_library_connecting
import quay.ui.resources.account_library_offline
import quay.ui.resources.account_library_synced
import quay.ui.resources.account_library_syncing
import quay.ui.resources.account_pause_metered
import quay.ui.resources.account_pause_metered_body
import quay.ui.resources.account_sign_out
import quay.ui.resources.account_stream_cache
import quay.ui.resources.account_stream_cache_body
import quay.ui.resources.account_switch_profile
import quay.ui.resources.account_title
import quay.ui.resources.action_retry
import quay.ui.resources.attribution_data
import quay.ui.resources.language_body
import quay.ui.resources.language_device
import quay.ui.resources.language_device_current
import quay.ui.resources.language_title
import quay.ui.resources.nav_downloads
import quay.ui.resources.watch_sync_email
import quay.ui.resources.watch_sync_failed
import quay.ui.resources.watch_sync_intro
import quay.ui.resources.watch_sync_link
import quay.ui.resources.watch_sync_link_failed
import quay.ui.resources.watch_sync_linking
import quay.ui.resources.watch_sync_loading
import quay.ui.resources.watch_sync_password
import quay.ui.resources.watch_sync_pending
import quay.ui.resources.watch_sync_refresh
import quay.ui.resources.watch_sync_rejected
import quay.ui.resources.watch_sync_status_failed
import quay.ui.resources.watch_sync_synced
import quay.ui.resources.watch_sync_title
import quay.ui.resources.watch_sync_unavailable
import quay.ui.resources.watch_sync_unlink
import quay.ui.resources.watch_sync_unlink_failed
import quay.ui.resources.watch_sync_unreachable
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.QuaySession
import quay.ui.shared.pagePadding
import quay.ui.shared.pairing.SignInTvSection
import quay.ui.shared.restore.rememberPageScrollState
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.tvSnapScroll

@Composable
fun SharedAccountScreen(
    session: QuaySession,
    platform: QuayPlatformBridge,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    // A TV signs in other TVs no more than it types codes; phones, computers and browsers do.
    signInTvs: Boolean = !LocalTvMode.current,
    extra: @Composable ColumnScope.() -> Unit = {},
) {
    val powerSync = session.store.powerSync
    val sync by powerSync.currentStatus.asFlow().collectAsStateWithLifecycle(initialValue = powerSync.currentStatus)
    val pauseOnMetered by platform.pauseOnMetered.collectAsStateWithLifecycle()
    val scroll = rememberPageScrollState()
    Column(
        modifier = modifier.fillMaxSize()
            .padding(pagePadding())
            .tvSnapScroll(scroll, Orientation.Vertical)
            .verticalScroll(scroll)
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.widthIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(
                text = quayString(Res.string.account_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(text = session.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = session.server,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = when {
                        sync.connected && sync.hasSynced == true -> quayString(Res.string.account_library_synced)
                        sync.connected -> quayString(Res.string.account_library_syncing)
                        sync.hasSynced == true -> quayString(Res.string.account_library_offline)
                        else -> quayString(Res.string.account_library_connecting)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (platform.supportsDownloads) {
                HorizontalDivider()
                Text(text = quayString(Res.string.nav_downloads), style = MaterialTheme.typography.titleMedium)
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
                        Text(
                            text = quayString(Res.string.account_pause_metered),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = quayString(Res.string.account_pause_metered_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = pauseOnMetered, onCheckedChange = platform::setPauseOnMetered)
                }
            }
            platform.streamCacheBytes?.let { StreamCacheSection(platform, it) }
            extra()
            if (signInTvs) SignInTvSection(platform, session.name)
            LanguageSection()
            WatchSyncSection(platform)
            session.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                session.onSwitchProfile?.let { switch ->
                    OutlinedButton(onClick = switch) { Text(quayString(Res.string.account_switch_profile)) }
                }
                OutlinedButton(onClick = onSignOut) { Text(quayString(Res.string.account_sign_out)) }
            }
            Text(
                text = quayString(Res.string.attribution_data),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private class WatchSyncException(val reason: StringResource) : Exception()

private suspend fun QuayPlatformBridge.watchSyncStatus(): LinkStatus = withApi { client ->
    val response = client.auth.getWatchSyncStatus()
    if (!response.success) throw WatchSyncException(Res.string.watch_sync_status_failed)
    response.body()
}

private suspend fun QuayPlatformBridge.linkWatchSync(email: String, password: String) = withApi { client ->
    val response = client.auth.linkWatchSyncAccount(WatchSyncLinkInputBody(email, password))
    when (response.status) {
        204 -> Unit
        400 -> throw WatchSyncException(Res.string.watch_sync_rejected)
        502 -> throw WatchSyncException(Res.string.watch_sync_unreachable)
        else -> throw WatchSyncException(Res.string.watch_sync_link_failed)
    }
}

private suspend fun QuayPlatformBridge.unlinkWatchSync() = withApi { client ->
    val response = client.auth.unlinkWatchSyncAccount()
    if (!response.success) throw WatchSyncException(Res.string.watch_sync_unlink_failed)
}

@Composable
private fun WatchSyncSection(platform: QuayPlatformBridge) {
    var status by remember { mutableStateOf<LinkStatus?>(null) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<StringResource?>(null) }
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
            error = failure.reason
        } catch (_: Exception) {
            error = Res.string.watch_sync_unavailable
        } finally {
            busy = false
        }
    }

    LaunchedEffect(platform) { perform() }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HorizontalDivider()
        Text(quayString(Res.string.watch_sync_title), style = MaterialTheme.typography.titleMedium)
        val current = status
        when {
            current?.linked == true -> {
                Text(
                    when (current.syncSucceeded) {
                        true -> quayString(Res.string.watch_sync_synced)
                        false -> quayString(Res.string.watch_sync_failed)
                        null -> quayString(Res.string.watch_sync_pending)
                    },
                )
                Row {
                    TextButton(onClick = {
                        scope.launch { perform() }
                    }, enabled = !busy) { Text(quayString(Res.string.watch_sync_refresh)) }
                    TextButton(onClick = { scope.launch { perform { platform.unlinkWatchSync() } } }, enabled = !busy) {
                        Text(quayString(Res.string.watch_sync_unlink))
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

            busy -> Text(quayString(Res.string.watch_sync_loading))

            else -> TextButton(onClick = { scope.launch { perform() } }) { Text(quayString(Res.string.action_retry)) }
        }
        error?.let { Text(quayString(it), color = MaterialTheme.colorScheme.error) }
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
        Text(quayString(Res.string.watch_sync_intro))
        OutlinedTextField(
            value = email,
            onValueChange = onEmailChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(quayString(Res.string.watch_sync_email)) },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        )
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(quayString(Res.string.watch_sync_password)) },
            singleLine = true,
            enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        Button(onClick = onLink, enabled = !busy && email.isNotBlank() && password.isNotEmpty()) {
            Text(quayString(if (busy) Res.string.watch_sync_linking else Res.string.watch_sync_link))
        }
    }
}

/** This device's app language: the system's, or one Quay offers. Changes apply immediately and persist. */
@Composable
private fun LanguageSection() {
    val settings = LocalLanguageSettings.current ?: return
    val selected by settings.selectedTag.collectAsStateWithLifecycle()
    val systemTag = LanguageMapping.resolve(null, Locale.current.toLanguageTag()).uiTag
    val systemName = LanguageMapping.offered.firstOrNull { it.tag == systemTag }?.nativeName
        ?: LanguageMapping.offered.firstOrNull { it.tag == systemTag.substringBefore('-') }?.nativeName
        ?: systemTag
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HorizontalDivider()
        Text(
            text = quayString(Res.string.language_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 12.dp),
        )
        Text(
            text = quayString(Res.string.language_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LanguageOption(
            label = quayString(Res.string.language_device),
            detail = quayString(Res.string.language_device_current, systemName),
            selected = selected == null,
            onSelect = { settings.select(null) },
        )
        LanguageMapping.offered.forEach { language ->
            LanguageOption(
                label = language.nativeName,
                detail = null,
                selected = selected == language.tag,
                onSelect = { settings.select(language.tag) },
            )
        }
    }
}

@Composable
private fun LanguageOption(label: String, detail: String?, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 16.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            detail?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** The stream cache sizes to pick from. */
private val STREAM_CACHE_SIZES = listOf(512L shl 20, 1L shl 30, 2L shl 30, 5L shl 30, 10L shl 30, 20L shl 30)

/** How much disk the stream cache may use. */
@Composable
private fun StreamCacheSection(platform: QuayPlatformBridge, sizeFlow: StateFlow<Long>) {
    val size by sizeFlow.collectAsStateWithLifecycle()
    val used by platform.streamCacheUsedBytes.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider(Modifier.padding(bottom = 8.dp))
        Text(text = quayString(Res.string.account_stream_cache), style = MaterialTheme.typography.titleMedium)
        Text(
            text = quayString(Res.string.account_stream_cache_body, formatFileBytes(used).ifEmpty { "0 MB" }),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in STREAM_CACHE_SIZES) {
                FilterChip(
                    selected = option == size,
                    onClick = { platform.setStreamCacheBytes(option) },
                    label = { Text(formatFileBytes(option)) },
                )
            }
        }
    }
}
