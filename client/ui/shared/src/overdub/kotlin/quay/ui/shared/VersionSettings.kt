package quay.ui.shared

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.action_cancel
import quay.ui.resources.action_retry
import quay.ui.resources.settings_version
import quay.ui.resources.updates_automatic
import quay.ui.resources.updates_bundled
import quay.ui.resources.updates_empty
import quay.ui.resources.updates_failed
import quay.ui.resources.updates_loading
import quay.ui.resources.updates_restart
import quay.ui.resources.updates_rollback
import quay.ui.resources.updates_running
import quay.ui.resources.updates_save
import quay.ui.resources.updates_saving
import quay.ui.resources.updates_title
import quay.ui.resources.updates_unavailable
import quay.ui.shared.screens.SettingsOption
import quay.ui.shared.tv.direction
import quay.ui.shared.tv.isDirection

/** Seven taps, clicks or presses of OK unlock the picker until Settings closes. */
@Composable
internal fun VersionSettings(versions: UpdateVersions, running: String) {
    var taps by remember { mutableIntStateOf(0) }
    var open by remember { mutableStateOf(false) }
    val selected by versions.selected.collectAsState()
    Column {
        TextButton(onClick = {
            taps++
            open = taps >= 7
        }) {
            Text(quayString(Res.string.settings_version, running))
        }
        if (selected != versions.initial) {
            Text(quayString(Res.string.updates_restart), style = MaterialTheme.typography.bodySmall)
        } else if (versions.rolledBack) {
            Text(quayString(Res.string.updates_rollback), color = MaterialTheme.colorScheme.error)
        }
    }
    if (open) VersionDialog(versions, running, selected) { open = false }
}

@Composable
private fun VersionDialog(versions: UpdateVersions, running: String, selected: String?, dismiss: () -> Unit) {
    var choice by remember { mutableStateOf(selected) }
    var updates by remember { mutableStateOf<List<PublishedUpdate>?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var offline by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(retry) {
        offline = false
        try {
            updates = versions.available()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            offline = true
        }
    }
    fun select(version: String?) {
        if (!saving) {
            failed = false
            choice = version
        }
    }

    AlertDialog(
        // The dialog has its own focus manager, separate from the Settings page's D-pad handling.
        modifier = Modifier.composed {
            val focus = LocalFocusManager.current
            onPreviewKeyEvent { it.type == KeyEventType.KeyDown && it.isDirection() && focus.moveFocus(it.direction()) }
        },
        onDismissRequest = { if (!saving) dismiss() },
        title = { Text(quayString(Res.string.updates_title)) },
        text = {
            val first = remember { FocusRequester() }
            LaunchedEffect(first) { first.requestFocus() }
            Column(
                Modifier.verticalScroll(rememberScrollState()).selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(quayString(Res.string.updates_running, running))
                SettingsOption(
                    quayString(Res.string.updates_automatic),
                    null,
                    choice == null,
                    { select(null) },
                    Modifier.focusRequester(first),
                )
                SettingsOption(
                    quayString(Res.string.updates_bundled, versions.bundled),
                    null,
                    choice == versions.bundled,
                    { select(versions.bundled) },
                )
                val entries = updates.orEmpty()
                if (selected != null && selected != versions.bundled && entries.none { it.version == selected }) {
                    SettingsOption(selected, null, choice == selected, { select(selected) })
                }
                for (entry in entries) {
                    SettingsOption(entry.version, entry.commit, choice == entry.version, { select(entry.version) })
                }
                when {
                    offline -> {
                        Text(quayString(Res.string.updates_unavailable))
                        TextButton(onClick = { retry++ }) { Text(quayString(Res.string.action_retry)) }
                    }

                    updates == null -> Text(quayString(Res.string.updates_loading))

                    entries.isEmpty() -> Text(quayString(Res.string.updates_empty))
                }
                if (failed) Text(quayString(Res.string.updates_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving && choice != selected,
                onClick = {
                    saving = true
                    failed = false
                    scope.launch {
                        try {
                            versions.choose(choice, updates.orEmpty())
                            dismiss()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failed = true
                            saving = false
                        }
                    }
                },
            ) { Text(quayString(if (saving) Res.string.updates_saving else Res.string.updates_save)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = !saving) { Text(quayString(Res.string.action_cancel)) }
        },
    )
}
