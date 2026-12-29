package quay.ui.shared

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.navigation3.runtime.NavKey
import kotlinx.coroutines.flow.mapNotNull
import quay.telemetry.Usage
import quay.telemetry.UsageScreen
import quay.ui.shared.navigation.QuayRoute
import quay.ui.shared.screens.contentLanguage

/** Reports which page is open and for how long ([Usage]); [page] says which, from snapshot state. */
@Composable
fun ReportScreens(page: () -> NavKey?) {
    val language = contentLanguage()
    LaunchedEffect(language) { Usage.speaks(language) }
    val current by rememberUpdatedState(page)
    LaunchedEffect(Unit) { Usage.screens(snapshotFlow { current() }.mapNotNull { it?.usageScreen() }) }
}

private fun NavKey.usageScreen(): UsageScreen? = when (this) {
    QuayRoute.Home -> UsageScreen("home")
    QuayRoute.Search -> UsageScreen("search")
    QuayRoute.Downloads -> UsageScreen("downloads")
    QuayRoute.Account -> UsageScreen("account")
    QuayRoute.Settings -> UsageScreen("settings")
    is QuayRoute.TitleDetail -> UsageScreen("title", titleId = titleId)
    is QuayRoute.CategoryList -> UsageScreen("category", row = source)
    else -> null
}

/** Reports that the page of [titleId] opened, once its [name] is known; see [Usage.opened]. */
@Composable
fun ReportTitleOpened(titleId: String, name: String) {
    // Again for a session that begins with the page open, so its name is known.
    val session by Usage.session.collectAsState()
    LaunchedEffect(titleId, name, session) { if (name.isNotBlank()) Usage.opened(titleId, name) }
}
