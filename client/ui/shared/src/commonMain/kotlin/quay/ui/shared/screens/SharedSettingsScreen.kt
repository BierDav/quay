package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import quay.api.generated.models.LinkStatus
import quay.api.generated.models.WatchSyncLinkInputBody
import quay.data.profiles.ProfileSetting
import quay.telemetry.Usage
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
import quay.ui.resources.account_sign_out_body
import quay.ui.resources.account_sign_out_title
import quay.ui.resources.account_stream_cache
import quay.ui.resources.account_stream_cache_body
import quay.ui.resources.action_cancel
import quay.ui.resources.action_retry
import quay.ui.resources.attribution_data
import quay.ui.resources.language_body
import quay.ui.resources.language_device
import quay.ui.resources.language_device_current
import quay.ui.resources.language_title
import quay.ui.resources.nav_downloads
import quay.ui.resources.profiles_add
import quay.ui.resources.profiles_default
import quay.ui.resources.settings_default_body
import quay.ui.resources.settings_device
import quay.ui.resources.settings_profiles
import quay.ui.resources.settings_title
import quay.ui.resources.usage_body
import quay.ui.resources.usage_share
import quay.ui.resources.usage_title
import quay.ui.resources.usage_unsaved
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
import quay.ui.shared.tv.TvLayer
import quay.ui.shared.tv.tvLayerStart
import quay.ui.shared.tv.tvRingShape
import quay.ui.shared.tv.tvSnapScroll

/** Windows whose page is at least this wide show the profile's settings and the device's side by side. */
private val TWO_COLUMNS_MIN_WIDTH = 840.dp

/** Set at startup only on builds that can install signed updates, including before a profile is open. */
internal var versionSettings: (@Composable () -> Unit)? = null

/**
 * The settings, grouped by whom they belong to: the profiles signed in here, then the one open ([session], with
 * [platform]; none while the picker asks who is watching), then this device. [deviceExtra] adds what only one kind of
 * device has.
 */
@Composable
fun SharedSettingsScreen(
    profiles: DeviceProfiles,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    session: QuaySession? = null,
    platform: QuayPlatformBridge? = null,
    error: String? = session?.error,
    // A TV signs in other TVs no more than it types codes; phones, computers and browsers do.
    signInTvs: Boolean = !LocalTvMode.current,
    deviceExtra: @Composable () -> Unit = {},
) {
    val scroll = rememberPageScrollState()
    // Android TV follows the TV's own language, so with no profile open it has nothing of its own to set.
    val hasDevice = platform != null || LocalLanguageSettings.current != null
    val people: @Composable () -> Unit = {
        Text(quayString(Res.string.settings_profiles), style = MaterialTheme.typography.titleLarge)
        ProfilesGroup(profiles, session, error)
        if (session != null && platform != null) {
            if (signInTvs) SettingsGroup { SignInTvSection(platform, session.name) }
            SettingsGroup { WatchSyncSection(platform) }
            UsageGroup(session.store.shareUsage)
        }
    }
    val device: @Composable () -> Unit = {
        if (hasDevice) Text(quayString(Res.string.settings_device), style = MaterialTheme.typography.titleLarge)
        if (platform?.supportsDownloads == true) SettingsGroup { DownloadsSection(platform) }
        platform?.streamCacheBytes?.let { SettingsGroup { StreamCacheSection(platform, it) } }
        deviceExtra()
        LanguageGroup()
        versionSettings?.invoke()
        Text(
            text = linked(quayString(Res.string.attribution_data), "TheTVDB.com", "https://thetvdb.com"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
    Surface(modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.padding(pagePadding()), contentAlignment = Alignment.TopCenter) {
            val wide = hasDevice && maxWidth >= TWO_COLUMNS_MIN_WIDTH
            Column(
                Modifier.fillMaxSize().tvSnapScroll(scroll, Orientation.Vertical).verticalScroll(scroll)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    Modifier.widthIn(max = if (wide) 1080.dp else 600.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    PageTopBar(quayString(Res.string.settings_title), onBack, Modifier.fillMaxWidth())
                    if (wide) {
                        Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                            SettingsColumn(Modifier.weight(1f), people)
                            SettingsColumn(Modifier.weight(1f), device)
                        }
                    } else {
                        SettingsColumn(content = people)
                        SettingsColumn(content = device)
                    }
                }
            }
        }
    }
}

/** [text] with [name] in it opening [url], as TheTVDB asks of whoever shows its data. */
private fun linked(text: String, name: String, url: String) = buildAnnotatedString {
    append(text)
    val start = text.indexOf(name)
    if (start >= 0) {
        val underlined = TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))
        addLink(LinkAnnotation.Url(url, underlined), start, start + name.length)
    }
}

@Composable
private fun SettingsColumn(modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }

/** One subject's settings on a surface of their own. */
@Composable
fun SettingsGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

/** Everyone signed in on this device, each to be signed out on their own, and a way to add someone. */
@Composable
private fun ProfilesGroup(profiles: DeviceProfiles, session: QuaySession?, error: String?) {
    var leaving by remember { mutableStateOf<ProfileChoice?>(null) }
    SettingsGroup {
        for (profile in profiles.choices) {
            ProfileRow(
                profile,
                session.takeIf { it?.open == profile },
                // A profile on its own opens at startup anyway.
                onDefault = { default: Boolean -> profiles.actions.setDefault(profile.takeIf { default }) }
                    .takeIf { profiles.choices.size > 1 },
                onSignOut = { leaving = profile },
            )
        }
        if (profiles.choices.size > 1) {
            Text(
                quayString(Res.string.settings_default_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        FilledTonalButton(onClick = profiles.actions::add) {
            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.padding(end = 8.dp).size(18.dp))
            Text(quayString(Res.string.profiles_add))
        }
    }
    leaving?.let { profile ->
        TvLayer { layer ->
            AlertDialog(
                onDismissRequest = { leaving = null },
                modifier = layer,
                title = { Text(quayString(Res.string.account_sign_out_title, profile.name)) },
                text = { Text(quayString(Res.string.account_sign_out_body)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            leaving = null
                            profiles.actions.signOut(profile)
                        },
                        modifier = Modifier.testTag(CONFIRM_SIGN_OUT_TAG),
                    ) { Text(quayString(Res.string.account_sign_out)) }
                },
                dismissButton = {
                    TextButton(onClick = { leaving = null }, modifier = Modifier.tvLayerStart()) {
                        Text(quayString(Res.string.action_cancel))
                    }
                },
            )
        }
    }
}

/** The tag of the button that confirms signing a profile out. */
internal const val CONFIRM_SIGN_OUT_TAG = "confirm-sign-out"

/** The tag of the button that signs [profile] out, in the settings. */
fun signOutTag(profile: ProfileChoice): String = "sign-out-${profile.server}-${profile.id}"

/** The tag of the star that opens [profile] at startup, in the settings. */
fun defaultTag(profile: ProfileChoice): String = "default-${profile.server}-${profile.id}"

/** [profile] with its photo, and its library's state while it is the one open, in [session]. */
@Composable
private fun ProfileRow(
    profile: ProfileChoice,
    session: QuaySession?,
    onDefault: ((Boolean) -> Unit)?,
    onSignOut: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ProfilePhoto(
            profile,
            Modifier.size(56.dp).clip(shape).background(MaterialTheme.colorScheme.primaryContainer)
                .border(1.dp, Color.White.copy(alpha = 0.14f), shape),
        ) { initial ->
            Text(
                initial,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(profile.name, style = MaterialTheme.typography.titleMedium)
            Text(
                profile.server.substringAfter("://"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            session?.let { LibraryStatus(it) }
        }
        if (onDefault != null) {
            IconToggleButton(
                checked = profile.default,
                onCheckedChange = onDefault,
                modifier = Modifier.testTag(defaultTag(profile)),
            ) {
                Icon(
                    if (profile.default) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                    contentDescription = quayString(Res.string.profiles_default),
                )
            }
        }
        TextButton(onClick = onSignOut, modifier = Modifier.testTag(signOutTag(profile))) {
            Text(quayString(Res.string.account_sign_out))
        }
    }
}

@Composable
private fun LibraryStatus(session: QuaySession) {
    val powerSync = session.store.powerSync
    val sync by powerSync.currentStatus.asFlow().collectAsStateWithLifecycle(initialValue = powerSync.currentStatus)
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

@Composable
private fun ColumnScope.DownloadsSection(platform: QuayPlatformBridge) {
    val pauseOnMetered by platform.pauseOnMetered.collectAsStateWithLifecycle()
    Text(text = quayString(Res.string.nav_downloads), style = MaterialTheme.typography.titleMedium)
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
            Text(text = quayString(Res.string.account_pause_metered), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = quayString(Res.string.account_pause_metered_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = pauseOnMetered, onCheckedChange = {
            Usage.feature("pause_on_metered", if (it) "on" else "off")
            platform.setPauseOnMetered(it)
        })
    }
}

/** What the server collects of the open profile, and the switch that ends it; nothing where it collects nothing. */
@Composable
internal fun UsageGroup(share: ProfileSetting) {
    val offered by Usage.offered.collectAsStateWithLifecycle()
    if (!offered) return
    val on by share.enabled.collectAsStateWithLifecycle(initialValue = false)
    var unsaved by remember(share) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    SettingsGroup {
        Text(quayString(Res.string.usage_title), style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 16.dp)) {
                Text(quayString(Res.string.usage_share), style = MaterialTheme.typography.bodyLarge)
                Text(
                    quayString(Res.string.usage_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = on,
                onCheckedChange = { shared -> scope.launch { unsaved = !share.set(shared) } },
                modifier = Modifier.testTag(USAGE_SWITCH_TAG),
            )
        }
        if (unsaved) Text(quayString(Res.string.usage_unsaved), color = MaterialTheme.colorScheme.error)
    }
}

/** The tag of the switch that shares usage data, in the settings. */
internal const val USAGE_SWITCH_TAG = "share-usage"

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
                    TextButton(onClick = {
                        scope.launch {
                            perform {
                                platform.unlinkWatchSync()
                                Usage.feature("watch_sync", "unlink")
                            }
                        }
                    }, enabled = !busy) {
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
                            Usage.feature("watch_sync", "link")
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
            modifier = Modifier.fillMaxWidth().tvRingShape(FieldCorner),
            label = { Text(quayString(Res.string.watch_sync_email)) },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        )
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            modifier = Modifier.fillMaxWidth().tvRingShape(FieldCorner),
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
private fun LanguageGroup() {
    val settings = LocalLanguageSettings.current ?: return
    val selected by settings.selectedTag.collectAsStateWithLifecycle()
    val systemTag = LanguageMapping.resolve(null, Locale.current.toLanguageTag()).uiTag
    val systemName = LanguageMapping.offered.firstOrNull { it.tag == systemTag }?.nativeName
        ?: LanguageMapping.offered.firstOrNull { it.tag == systemTag.substringBefore('-') }?.nativeName
        ?: systemTag
    SettingsGroup(Modifier.selectableGroup()) {
        Text(text = quayString(Res.string.language_title), style = MaterialTheme.typography.titleMedium)
        Text(
            text = quayString(Res.string.language_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SettingsOption(
            label = quayString(Res.string.language_device),
            detail = quayString(Res.string.language_device_current, systemName),
            selected = selected == null,
            onSelect = {
                Usage.feature("language", "device")
                settings.select(null)
            },
        )
        LanguageMapping.offered.forEach { language ->
            SettingsOption(
                label = language.nativeName,
                detail = null,
                selected = selected == language.tag,
                onSelect = {
                    Usage.feature("language", language.tag)
                    settings.select(language.tag)
                },
            )
        }
    }
}

@Composable
internal fun SettingsOption(
    label: String,
    detail: String?,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().tvRingShape(8.dp)
            .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton)
            .padding(vertical = 4.dp),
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
                    onClick = {
                        Usage.feature("stream_cache", formatFileBytes(option))
                        platform.setStreamCacheBytes(option)
                    },
                    label = { Text(formatFileBytes(option)) },
                )
            }
        }
    }
}
