package quay.ui.shared.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState

/** What shows while no profile is open: the picker, and the settings its button opens, with Back between them. */
@Composable
fun ProfileGate(profiles: DeviceProfiles, error: String?, modifier: Modifier = Modifier) {
    var settings by rememberSaveable { mutableStateOf(false) }
    val back = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(back, isBackEnabled = settings, onBackCompleted = { settings = false })
    if (settings) {
        SharedSettingsScreen(profiles, onBack = { settings = false }, modifier = modifier, error = error)
    } else {
        SharedProfilePickerScreen(
            profiles = profiles.choices,
            onPick = profiles.actions::pick,
            onAdd = profiles.actions::add,
            onSettings = { settings = true },
            modifier = modifier,
            error = error,
        )
    }
}
