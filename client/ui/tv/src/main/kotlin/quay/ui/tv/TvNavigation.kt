package quay.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.tv.material3.DrawerValue
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.ModalNavigationDrawer
import androidx.tv.material3.NavigationDrawerItem
import androidx.tv.material3.Text
import androidx.tv.material3.rememberDrawerState
import quay.ui.shared.home.HomeUiState

/** Room the collapsed sidebar takes on the left of every top-level screen. */
private val TvRailWidth = 88.dp

/** The sidebar's destinations, top to bottom. */
internal enum class TvTab(val label: String, val icon: ImageVector) {
    SEARCH("Search", Icons.Rounded.Search),
    HOME("Home", Icons.Rounded.Home),
    ACCOUNT("Account", Icons.Rounded.AccountCircle),
    ;

    /** What takes focus when the user opens this destination. */
    val initialFocus: String get() = if (this == HOME) HOME_INITIAL_FOCUS else TV_CONTENT_FOCUS
}

/** A title page opened on top of the sidebar screens; [id] keeps its saved state apart from other pages. */
private class TvTitleEntry(val id: Int, val titleId: String) {
    val focus = TvFocusMemory(TITLE_INITIAL_FOCUS)
}

/** Title pages survive the activity being recreated, for example while the player is in front. */
private val TitleStackSaver = listSaver<SnapshotStateList<TvTitleEntry>, String>(
    save = { stack -> stack.map { it.titleId } },
    restore = { ids -> ids.mapIndexed { index, id -> TvTitleEntry(index, id) }.toMutableStateList() },
)

/**
 * The signed-in app: a Netflix-style sidebar with Search, Home and Account, and title pages that open full screen
 * above it. Back closes a title page, then returns to Home, then opens the sidebar, and only then leaves the app.
 */
@Composable
internal fun TvSignedInApp(
    session: TvSession,
    homeState: HomeUiState,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by rememberSaveable { mutableStateOf(TvTab.HOME) }
    val titles = rememberSaveable(saver = TitleStackSaver) { mutableStateListOf() }
    val tabFocus = remember { TvTab.entries.associateWith { TvFocusMemory(it.initialFocus) } }
    val holder = rememberSaveableStateHolder()
    val sidebarFocus = remember { FocusRequester() }
    var sidebarFocused by remember { mutableStateOf(false) }
    var searchFocusRequest by remember { mutableIntStateOf(0) }
    val open: (String) -> Unit = { titleId ->
        // Search composes again when the title page closes; don't let it grab the field and the keyboard again.
        searchFocusRequest = 0
        titles.add(TvTitleEntry((titles.maxOfOrNull { it.id } ?: 0) + 1, titleId))
    }
    BackHandler(enabled = titles.isNotEmpty()) {
        val closed = titles.removeAt(titles.lastIndex)
        holder.removeState("title-${closed.id}")
        (titles.lastOrNull()?.focus ?: tabFocus.getValue(tab)).restore(fallback = null)
    }
    BackHandler(enabled = titles.isEmpty() && (tab != TvTab.HOME || !sidebarFocused)) {
        if (tab != TvTab.HOME) {
            tab = TvTab.HOME
            tabFocus.getValue(TvTab.HOME).restore(fallback = HOME_INITIAL_FOCUS)
        } else {
            runCatching { sidebarFocus.requestFocus() }
        }
    }

    val top = titles.lastOrNull()
    if (top != null) {
        holder.SaveableStateProvider("title-${top.id}") {
            TvTitleScreen(top.titleId, session, top.focus, open, modifier)
        }
        return
    }
    TvSidebar(
        selected = tab,
        selectedFocus = sidebarFocus,
        onFocusChange = { sidebarFocused = it },
        onSelect = { selected ->
            tab = selected
            // Search starts in the field with the keyboard up; the other tabs return to where focus last was.
            if (selected == TvTab.SEARCH) {
                searchFocusRequest++
            } else {
                tabFocus.getValue(selected).restore(fallback = selected.initialFocus)
            }
        },
        modifier = modifier,
    ) {
        holder.SaveableStateProvider(tab.name) {
            val focus = tabFocus.getValue(tab)
            when (tab) {
                TvTab.HOME -> TvHomeScreen(homeState, session, focus, open)
                TvTab.SEARCH -> TvSearchScreen(session, focus, searchFocusRequest, open)
                TvTab.ACCOUNT -> TvAccountScreen(session, focus, onSignOut)
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun TvSidebar(
    selected: TvTab,
    selectedFocus: FocusRequester,
    onFocusChange: (Boolean) -> Unit,
    onSelect: (TvTab) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    ModalNavigationDrawer(
        drawerState = drawerState,
        scrimBrush = Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.9f), Color.Transparent)),
        modifier = modifier,
        drawerContent = {
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .padding(horizontal = 12.dp, vertical = TvSafeVertical)
                    .selectableGroup()
                    // Entering the sidebar lands on the open destination, not on whichever icon is nearest.
                    .focusProperties { enter = { selectedFocus } }
                    .focusGroup()
                    .onFocusChanged { onFocusChange(it.hasFocus) },
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            ) {
                TvTab.entries.forEach { tab ->
                    NavigationDrawerItem(
                        selected = tab == selected,
                        onClick = { onSelect(tab) },
                        leadingContent = { Icon(tab.icon, contentDescription = null) },
                        modifier = if (tab == selected) Modifier.focusRequester(selectedFocus) else Modifier,
                    ) { Text(tab.label) }
                }
            }
        },
    ) {
        Box(Modifier.fillMaxSize().padding(start = TvRailWidth)) { content() }
    }
}
