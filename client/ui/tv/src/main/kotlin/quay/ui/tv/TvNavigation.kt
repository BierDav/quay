package quay.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import quay.telemetry.Usage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.nav_account
import quay.ui.resources.nav_home
import quay.ui.resources.nav_search
import quay.ui.resources.tv_hold_stop
import quay.ui.resources.tv_now_playing
import quay.ui.shared.ArtworkImage
import quay.ui.shared.ReportScreens
import quay.ui.shared.home.HomeLibrary
import quay.ui.shared.navigation.QuayRoute
import quay.ui.shared.rememberAccountAvatar
import quay.ui.shared.restore.KeepPagesSaved
import quay.ui.shared.restore.LocalPageMemory
import quay.ui.shared.restore.PageMemoryOf
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.dropMissingTitles
import quay.ui.shared.tv.TvPlayerDock
import quay.ui.shared.tv.TvSidebarBackHandler
import quay.ui.shared.tv.nowPlayingActions

/** Room the collapsed sidebar takes on the left of every top-level screen. */
private val TvRailWidth = 88.dp

/** The sidebar's destinations, top to bottom. */
internal enum class TvTab(val label: StringResource, val icon: ImageVector) {
    SEARCH(Res.string.nav_search, Icons.Rounded.Search),
    HOME(Res.string.nav_home, Icons.Rounded.Home),
    ACCOUNT(Res.string.nav_account, Icons.Rounded.AccountCircle),
    ;

    /** What takes focus when the user opens this destination. */
    val initialFocus: String get() = if (this == HOME) HOME_INITIAL_FOCUS else TV_CONTENT_FOCUS

    /** The page this destination is, as the phone and the desktop name it. */
    val route: QuayRoute
        get() = when (this) {
            SEARCH -> QuayRoute.Search
            HOME -> QuayRoute.Home
            ACCOUNT -> QuayRoute.Account
        }

    companion object {
        /** The destination the stack [routes] starts with; Home for one the TV has not. */
        fun of(routes: List<QuayRoute>): TvTab = entries.firstOrNull { it.route == routes.firstOrNull() } ?: HOME
    }
}

/**
 * A title page opened on top of the sidebar screens; [id] keeps its saved state apart from other pages. A page the
 * last run left open focuses [initialFocus], the item that had focus then.
 */
private class TvTitleEntry(val id: Int, val titleId: String, initialFocus: String? = null) {
    val route = QuayRoute.TitleDetail(titleId)
    val focus = TvFocusMemory(initialFocus ?: TITLE_INITIAL_FOCUS)
}

/** The title pages [keeper] kept from the last run, bottom first, each to focus what it had focused. */
private fun restoredTitles(keeper: UiStateKeeper?): SnapshotStateList<TvTitleEntry> = keeper?.initialStack.orEmpty()
    .filterIsInstance<QuayRoute.TitleDetail>()
    .mapIndexed { index, route -> TvTitleEntry(index + 1, route.titleId, keeper?.page(route)?.focus) }
    .toMutableStateList()

/**
 * Title pages survive the activity being recreated, for example while the player is in front, each to focus what
 * [keeper] noted it had focused: Android may have ended the process meanwhile, and a new keeper read it from disk.
 */
private fun titleStackSaver(keeper: UiStateKeeper?) = listSaver<SnapshotStateList<TvTitleEntry>, String>(
    save = { stack -> stack.map { it.titleId } },
    restore = { ids ->
        ids.mapIndexed { index, id -> TvTitleEntry(index, id, keeper?.page(QuayRoute.TitleDetail(id))?.focus) }
            .toMutableStateList()
    },
)

/** How long a page the last run left open waits for its focused item to come back before focusing its default. */
private const val RESTORED_FOCUS_TIMEOUT_MS = 5_000L

/** The page in sight: the title page on top, or else the [tab]'s, where [settings] are open over Account. */
private fun openPage(titles: List<TvTitleEntry>, tab: TvTab, settings: Boolean): QuayRoute =
    titles.lastOrNull()?.route ?: if (tab == TvTab.ACCOUNT && settings) QuayRoute.Settings else tab.route

/**
 * The signed-in app: a Netflix-style sidebar with Search, Home and Account, and title pages that open full screen
 * above it. Back closes a title page, then returns to Home, then opens the sidebar, and only then leaves the app;
 * while [dock]'s player plays docked, Back at Home brings it back full screen instead ([TvSidebarBackHandler]).
 */
@Composable
internal fun TvSignedInApp(
    session: TvSession,
    library: HomeLibrary,
    modifier: Modifier = Modifier,
    dock: TvPlayerDock? = null,
) {
    val keeper = session.uiState
    // Opens where it was when the app last quit: the same destination, with the same title pages over it.
    var tab by rememberSaveable { mutableStateOf(keeper?.let { TvTab.of(it.initialStack) } ?: TvTab.HOME) }
    // The settings are open over who's watching, which choosing Account always comes back to.
    var settings by rememberSaveable { mutableStateOf(false) }
    val titles = rememberSaveable(saver = titleStackSaver(keeper)) { restoredTitles(keeper) }
    if (keeper != null) KeepTvStack(keeper, session, tab, titles)
    val tabFocus = remember { tabFocusOf(keeper) }
    RestoredFocusFallback(titles, tabFocus.getValue(tab), tab.initialFocus)
    ReportScreens { openPage(titles, tab, settings) }
    val holder = rememberSaveableStateHolder()
    val sidebarFocus = remember { FocusRequester() }
    var sidebarFocused by remember { mutableStateOf(false) }
    var searchFocusRequest by remember { mutableIntStateOf(0) }
    val open: (String) -> Unit = { titleId ->
        // Search composes again when the title page closes; don't let it grab the field and the keyboard again.
        searchFocusRequest = 0
        Usage.opening(titleId)
        titles.add(TvTitleEntry((titles.maxOfOrNull { it.id } ?: 0) + 1, titleId))
    }
    BackHandler(enabled = titles.isNotEmpty()) {
        val closed = titles.removeAt(titles.lastIndex)
        holder.removeState("title-${closed.id}")
        (titles.lastOrNull()?.focus ?: tabFocus.getValue(tab)).restore(fallback = null)
    }
    TvSidebarBackHandler(
        enabled = titles.isEmpty(),
        atHome = tab == TvTab.HOME,
        sidebarFocused = sidebarFocused,
        dock = dock,
    ) {
        if (tab != TvTab.HOME) {
            tab = TvTab.HOME
            tabFocus.getValue(TvTab.HOME).restore(fallback = HOME_INITIAL_FOCUS)
        } else {
            runCatching { sidebarFocus.requestFocus() }
        }
    }

    // Above the title pages, which take the sidebar's place, so coming back from one still has it.
    val avatarUrl = rememberAccountAvatar(session.store.profileId, session.platform)
    val top = titles.lastOrNull()
    if (top != null) {
        holder.SaveableStateProvider("title-${top.id}") {
            TvPage(keeper, top.route, top.focus) { TvTitleScreen(top.titleId, session, top.focus, open, modifier) }
        }
        return
    }
    TvSidebar(
        selected = tab,
        avatarUrl = avatarUrl,
        dock = dock,
        selectedFocus = sidebarFocus,
        onFocusChange = { sidebarFocused = it },
        onSelect = { selected ->
            tab = selected
            settings = false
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
            TvPage(keeper, tab.route, focus) {
                when (tab) {
                    TvTab.HOME -> TvHomeScreen(library, session, focus, open)

                    TvTab.SEARCH -> TvSearchScreen(session, focus, searchFocusRequest, open)

                    TvTab.ACCOUNT -> TvAccountScreen(session, focus, settings, { settings = it }) {
                        tab = TvTab.HOME
                        tabFocus.getValue(TvTab.HOME).restore(fallback = HOME_INITIAL_FOCUS)
                    }
                }
            }
        }
    }
}

/**
 * Keeps [keeper] up to date with the open destination ([tab]) and [titles], and saves the pages' scroll, season and
 * focus once they settle; title pages whose titles were deleted since the last run are dropped, as the app opens and
 * once the library caught up.
 */
@Composable
private fun KeepTvStack(
    keeper: UiStateKeeper,
    session: TvSession,
    tab: TvTab,
    titles: SnapshotStateList<TvTitleEntry>,
) {
    val open by rememberUpdatedState(tab)
    LaunchedEffect(keeper) {
        snapshotFlow { listOf(open.route) + titles.map { it.route } }.collect(keeper::setStack)
    }
    LaunchedEffect(keeper) {
        dropMissingTitles(session.store, TvTitleStack(titles), titles.map { it.titleId })
    }
    KeepPagesSaved(keeper)
}

/**
 * Gives [route]'s page its memory in [keeper]: it scrolls back to where it was, keeps its season and search, and
 * [focus] notes the item that has focus, so the page comes back to it after a restart.
 */
@Composable
private fun TvPage(keeper: UiStateKeeper?, route: QuayRoute, focus: TvFocusMemory, content: @Composable () -> Unit) {
    PageMemoryOf(keeper, route) {
        val memory = LocalPageMemory.current
        DisposableEffect(memory, focus) {
            focus.page = memory
            onDispose { if (focus.page === memory) focus.page = null }
        }
        content()
    }
}

/**
 * Focuses the open page's default item if the item it waits for from the last run doesn't turn up in time, such as
 * a row that is gone, so the remote always has something to move from. The open page is the top of [titles], or the
 * destination [tabFocus] belongs to, whose default is [tabDefault].
 */
@Composable
private fun RestoredFocusFallback(titles: List<TvTitleEntry>, tabFocus: TvFocusMemory, tabDefault: String) {
    val top = titles.lastOrNull()
    val focus = top?.focus ?: tabFocus
    val fallback = if (top != null) TITLE_INITIAL_FOCUS else tabDefault
    LaunchedEffect(focus) {
        val waiting = focus.restoreKey ?: return@LaunchedEffect
        if (waiting == fallback) return@LaunchedEffect
        delay(RESTORED_FOCUS_TIMEOUT_MS)
        if (focus.restoreKey == waiting) focus.restoreKey = fallback
    }
}

/** Each destination's focus memory; the one the last run left open focuses what it had focused then. */
private fun tabFocusOf(keeper: UiStateKeeper?): Map<TvTab, TvFocusMemory> =
    TvTab.entries.associateWith { TvFocusMemory(keeper?.page(it.route)?.focus ?: it.initialFocus) }

/** [titles] as the routes they show, so pages can be dropped from it like from any other stack. */
private class TvTitleStack(private val titles: SnapshotStateList<TvTitleEntry>) : AbstractMutableList<NavKey>() {
    override val size: Int get() = titles.size

    override fun get(index: Int): NavKey = titles[index].route

    override fun add(index: Int, element: NavKey) {
        // The sidebar is under the title pages; a stack emptied of titles leaves it, not a Home page on top.
        if (element != QuayRoute.Home) error("Only title pages are dropped from the TV's stack")
    }

    override fun removeAt(index: Int): NavKey = titles.removeAt(index).route

    override fun set(index: Int, element: NavKey): NavKey = error("Title pages are only dropped")
}

/**
 * The sidebar: a rail of icons that opens over the screen, with labels, while it has focus. It slides open and
 * closed over [SIDEBAR_MOTION_MS] with only its items laid out again and the scrim fading in its own layer, where
 * Compose for TV's drawer animated its width and items for some 20 frames that each laid out the screen beside it.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvSidebar(
    selected: TvTab,
    avatarUrl: String?,
    dock: TvPlayerDock?,
    selectedFocus: FocusRequester,
    onFocusChange: (Boolean) -> Unit,
    onSelect: (TvTab) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val scrim by animateFloatAsState(if (open) 1f else 0f, tween(SIDEBAR_MOTION_MS), label = "sidebar-scrim")
    Box(modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().padding(start = TvRailWidth)) { content() }
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = scrim }.background(SidebarScrim))
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = 12.dp, vertical = TvSafeVertical)
                .selectableGroup()
                // Entering the sidebar lands on the open destination, not on whichever icon is nearest.
                .focusProperties { enter = { selectedFocus } }
                // Before the group, so moving between its items is not a loss of focus.
                .onFocusChanged {
                    open = it.hasFocus
                    onFocusChange(it.hasFocus)
                }
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            // Above the destinations while the player plays docked: OK brings it back, holding OK stops it.
            if (dock?.docked == true) {
                dock.title?.let { title ->
                    TvNowPlayingItem(dock, title, open) { runCatching { selectedFocus.requestFocus() } }
                }
            }
            TvTab.entries.forEach { tab ->
                TvSidebarItem(
                    tab = tab,
                    selected = tab == selected,
                    open = open,
                    avatarUrl = avatarUrl.takeIf { tab == TvTab.ACCOUNT },
                    onClick = { onSelect(tab) },
                    modifier = if (tab == selected) Modifier.focusRequester(selectedFocus) else Modifier,
                )
            }
        }
    }
}

/** Darkens the screen behind the open sidebar, most on the left where its labels are. */
private val SidebarScrim = Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.9f), Color.Transparent))

/**
 * One destination: its icon, or the profile's photo ([avatarUrl]) over it once loaded, and its label while the sidebar
 * is [open]; light while focused.
 */
@Composable
private fun TvSidebarItem(
    tab: TvTab,
    selected: Boolean,
    open: Boolean,
    avatarUrl: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    // Compose for TV's drawer item colors.
    val container = when {
        focused -> colors.inverseSurface
        selected -> colors.secondaryContainer.copy(alpha = 0.4f)
        else -> Color.Transparent
    }
    val ink = when {
        focused -> colors.inverseOnSurface
        selected -> colors.onSecondaryContainer
        else -> colors.onSurface
    }.let { if (open || focused) it else it.copy(alpha = 0.8f) }
    val width by animateDpAsState(
        if (open) SidebarOpenWidth else SidebarIconWidth,
        tween(SIDEBAR_MOTION_MS),
        label = "sidebar-item-width",
    )
    Row(
        modifier
            .width(width)
            .height(48.dp)
            .clip(CircleShape)
            .background(container)
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides ink) {
            Box(Modifier.width(SidebarIconWidth), contentAlignment = Alignment.Center) {
                Icon(tab.icon, contentDescription = if (open) null else quayString(tab.label))
                if (avatarUrl != null) {
                    ArtworkImage(
                        avatarUrl,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp).clip(CircleShape),
                    )
                }
            }
            if (open) {
                Text(
                    quayString(tab.label),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/**
 * "Now playing", atop the sidebar while [dock]'s player plays docked: an icon in the rail, and what plays with how to
 * stop it while the sidebar is [open]. OK brings the player back full screen; holding OK stops it.
 */
@Composable
private fun TvNowPlayingItem(
    dock: TvPlayerDock,
    title: String,
    open: Boolean,
    modifier: Modifier = Modifier,
    afterStop: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    val ink = if (focused) colors.inverseOnSurface else colors.primary
    val description = quayString(Res.string.tv_now_playing, title)
    Row(
        modifier
            .width(if (open) SidebarOpenWidth else SidebarIconWidth)
            .height(if (open) 64.dp else 48.dp)
            .clip(if (open) RoundedCornerShape(24.dp) else CircleShape)
            .background(if (focused) colors.inverseSurface else colors.primary.copy(alpha = 0.16f))
            .semantics { contentDescription = description }
            .nowPlayingActions(dock, interaction, afterStop),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides ink) {
            Box(Modifier.width(SidebarIconWidth), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.PlayCircle, contentDescription = null)
            }
            if (open) {
                Column(Modifier.padding(end = 16.dp)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        quayString(Res.string.tv_hold_stop),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        color = ink.copy(alpha = 0.75f),
                    )
                }
            }
        }
    }
}

/** A sidebar item's width: just its icon in the rail, with its label while open. */
private val SidebarIconWidth = 56.dp
private val SidebarOpenWidth = 256.dp

/** How long the sidebar takes to open or close. */
private const val SIDEBAR_MOTION_MS = 200
