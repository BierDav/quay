package androidx.activity.compose

import androidx.compose.runtime.Composable
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState

/** Android's, for its TV screens (ui/tv): the remote's Back comes to the same handlers as the shared pages' ([quay.ui.shared.tv.TvRemote]). */
@Composable
fun BackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    val back = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(back, isBackEnabled = enabled, onBackCompleted = onBack)
}
