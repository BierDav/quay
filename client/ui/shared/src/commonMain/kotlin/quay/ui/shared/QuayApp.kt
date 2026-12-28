package quay.ui.shared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.savedstate.serialization.SavedStateConfiguration
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import org.jetbrains.compose.resources.StringResource
import quay.data.model.ProfileId
import quay.data.model.TitleSummary
import quay.data.sync.ProfileSyncStore
import quay.telemetry.Usage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.nav_account
import quay.ui.resources.nav_downloads
import quay.ui.resources.nav_home
import quay.ui.resources.nav_search
import quay.ui.shared.connect.ConnectCastTargets
import quay.ui.shared.connect.ConnectHost
import quay.ui.shared.connect.ConnectOverlay
import quay.ui.shared.connect.QuayConnect
import quay.ui.shared.connect.connectBarClearance
import quay.ui.shared.connect.connectTouchpad
import quay.ui.shared.home.HomeLibrary
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.home.rememberHomeLibrary
import quay.ui.shared.navigation.QuayRoute
import quay.ui.shared.navigation.TopLevelDestination
import quay.ui.shared.restore.KeepUiState
import quay.ui.shared.restore.PageMemoryOf
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.dropMissingTitles
import quay.ui.shared.screens.LocalLibraryConnect
import quay.ui.shared.screens.LocalTitlePreferenceScope
import quay.ui.shared.screens.SharedCategoryScreen
import quay.ui.shared.screens.SharedDownloadsScreen
import quay.ui.shared.screens.SharedHomeScreen
import quay.ui.shared.screens.SharedProfilePickerScreen
import quay.ui.shared.screens.SharedSearchScreen
import quay.ui.shared.screens.SharedSettingsScreen
import quay.ui.shared.screens.SharedTitleScreen
import quay.ui.shared.tv.LocalTvFocusHost
import quay.ui.shared.tv.LocalTvFocusMemory
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.LocalTvPlayerDock
import quay.ui.shared.tv.TvFocusHost
import quay.ui.shared.tv.TvRail
import quay.ui.shared.tv.TvSidebarBackHandler
import quay.ui.shared.tv.tvRailFocus
import quay.ui.shared.tv.tvRailItem
import quay.ui.theme.QuayTheme

private val QuayRouteSavedStateConfig = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(QuayRoute.Home::class, QuayRoute.Home.serializer())
            subclass(QuayRoute.Search::class, QuayRoute.Search.serializer())
            subclass(QuayRoute.Downloads::class, QuayRoute.Downloads.serializer())
            subclass(QuayRoute.Account::class, QuayRoute.Account.serializer())
            subclass(QuayRoute.Settings::class, QuayRoute.Settings.serializer())
            subclass(QuayRoute.TitleDetail::class, QuayRoute.TitleDetail.serializer())
            subclass(QuayRoute.CategoryList::class, QuayRoute.CategoryList.serializer())
        }
    }
}

/**
 * The phone, tablet, macOS and browser app shell: one navigation model and one set of shared screens. Below
 * [RAIL_MIN_WIDTH] the destinations are a bottom bar; wider, on every platform, they are the same transparent side
 * rail that pages draw under. Platforms implement [QuayPlatformBridge] and may add room above the rail
 * ([railTopPadding], the Mac's traffic lights) or handle it ([railModifier], dragging the Mac window).
 * [windowInsets] is the safe area the shell keeps its chrome (rail, bottom bar, Connect) and pages' content in;
 * [imeInsets], the keyboard, only pushes pages' content up, never the chrome. [cast] is what the platform can cast
 * to besides Quay's own devices, which the open Connect bar lists in a section of its own. With [uiState] the app
 * opens on the pages it showed last, scrolled where they were, and keeps them there as the user moves.
 */
@Composable
fun QuayApp(
    homeViewModel: HomeViewModel,
    session: QuaySession,
    platform: QuayPlatformBridge,
    modifier: Modifier = Modifier,
    railModifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    applyTheme: Boolean = true,
    railTopPadding: Dp = 0.dp,
    windowInsets: WindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
    imeInsets: WindowInsets = WindowInsets.ime,
    searchRequests: Flow<Unit>? = null,
    forwardHistory: ForwardHistory? = null,
    connect: ConnectHost? = null,
    cast: ConnectCastTargets? = null,
    uiState: UiStateKeeper? = null,
) {
    val library = rememberHomeLibrary(homeViewModel)
    // With Connect, starting a title plays it on the device the Connect bar shows, while it shows one.
    val routed = remember(platform, connect) { connect?.let { ConnectRoutedBridge(platform, it.connect) } ?: platform }
    val content: @Composable () -> Unit = {
        // Saved pages, scroll and choices belong to one server's profile: another profile signed in after Android
        // recreated the activity starts clean instead of taking over the one before.
        key(session.server, session.store.profileId.value) {
            QuayAppContent(
                library = library,
                session = session,
                platform = routed,
                chrome = ShellChrome(
                    windowInsets = windowInsets,
                    imeInsets = imeInsets,
                    railTopPadding = railTopPadding,
                    railModifier = railModifier,
                    contentModifier = contentModifier,
                ),
                modifier = modifier,
                searchRequests = searchRequests,
                forwardHistory = forwardHistory,
                connect = ShellConnect(connect, cast),
                uiState = uiState,
            )
        }
    }
    if (applyTheme) {
        QuayTheme(content = content)
    } else {
        content()
    }
}

/** What a platform adds to the shell's navigation chrome; see [QuayApp]. */
internal class ShellChrome(
    val windowInsets: WindowInsets,
    val imeInsets: WindowInsets = WindowInsets(0),
    val railTopPadding: Dp = 0.dp,
    val railModifier: Modifier = Modifier,
    val contentModifier: Modifier = Modifier,
)

/** Windows at least this wide show the side rail; narrower ones (phones upright) the bottom bar. */
internal val RAIL_MIN_WIDTH = 600.dp

/** Plays through Quay Connect; everything else goes to the platform as it is. */
private class ConnectRoutedBridge(val inner: QuayPlatformBridge, private val connect: QuayConnect) :
    QuayPlatformBridge by inner {
    override fun play(request: PlaybackRequest) = connect.play(request, inner::play)
}

/** The platform without Connect's routing: plays always start on this device. */
private val QuayPlatformBridge.local: QuayPlatformBridge
    get() = (this as? ConnectRoutedBridge)?.inner ?: this

/** One top-level destination as the rail and the bottom bar show it. */
@Immutable
internal class NavItem(
    val destination: TopLevelDestination,
    val route: QuayRoute,
    val label: StringResource,
    val icon: @Composable () -> Unit,
)

@Composable
private fun QuayAppContent(
    library: HomeLibrary,
    session: QuaySession,
    platform: QuayPlatformBridge,
    chrome: ShellChrome,
    modifier: Modifier = Modifier,
    searchRequests: Flow<Unit>? = null,
    forwardHistory: ForwardHistory? = null,
    connect: ShellConnect = ShellConnect(),
    uiState: UiStateKeeper? = null,
) {
    val backStack = rememberKeptBackStack(uiState, session, forwardHistory)
    if (forwardHistory != null) TrackForwardHistory(backStack, forwardHistory)
    ReportScreens { backStack.lastOrNull() }
    var searchFocusRequest by remember { mutableIntStateOf(0) }
    LaunchedEffect(searchRequests) {
        searchRequests?.collect {
            if (backStack.lastOrNull() != QuayRoute.Search) switchTab(backStack, QuayRoute.Search)
            searchFocusRequest++
        }
    }
    val tv = LocalTvFocusHost.current
    if (tv != null) TvBackToRail(backStack, tv.rail)
    val activeDestination = when (backStack.firstOrNull()) {
        QuayRoute.Search -> TopLevelDestination.SEARCH
        QuayRoute.Downloads -> TopLevelDestination.DOWNLOADS
        QuayRoute.Account -> TopLevelDestination.ACCOUNT
        else -> TopLevelDestination.HOME
    }
    val avatarUrl = rememberAccountAvatar(session.store.profileId, platform)
    // Kept across back stack changes, so moving between pages leaves the rail's items alone.
    val items = remember(platform.supportsDownloads, avatarUrl) { navItems(platform.supportsDownloads, avatarUrl) }
    val onSelect: (NavItem) -> Unit = remember(backStack, tv) {
        { item ->
            if (tv != null && backStack.singleOrNull() == item.route) {
                tv.enterPage(item.route) { searchFocusRequest++ }
            } else {
                switchTab(backStack, item.route)
            }
        }
    }
    // Each page wears its own colours and keeps them; only the bar or rail takes on the top page's as you move.
    val titleThemes = remember { TitleThemes() }
    val neutral = MaterialTheme.colorScheme
    val schemeOf: (NavKey?) -> ColorScheme = { key ->
        (key as? QuayRoute.TitleDetail)?.let { titleThemes.scheme(it.titleId) } ?: neutral
    }
    val navColors = rememberEasedScheme { schemeOf(backStack.lastOrNull()) }
    val onSwipe: (PageSwipe?) -> Unit = { swipe ->
        if (swipe == null) {
            navColors.release()
        } else {
            navColors.follow(schemeOf(swipe.from), schemeOf(swipe.to), swipe.fraction)
        }
    }
    val pages: @Composable () -> Unit = {
        QuayNavHost(
            backStack = backStack,
            forwardHistory = forwardHistory,
            onSwipe = onSwipe,
            library = library,
            session = session,
            platform = platform,
            searchFocusRequest = searchFocusRequest,
            onSearchFocus = { searchFocusRequest = 0 },
            uiState = uiState,
        )
    }
    CompositionLocalProvider(
        LocalArtwork provides rememberArtwork(session.store),
        LocalTitleThemes provides titleThemes,
        LocalLibraryConnect provides connect.host?.connect,
        LocalTitlePreferenceScope provides rememberCoroutineScope(),
    ) {
        // A TV is always where its own remote plays: it has no Connect bar to pick another screen with.
        val bar = connect.host.takeUnless { LocalTvMode.current }
        BoxWithConstraints(modifier.fillMaxSize().connectTouchpad(bar)) {
            val wide = maxWidth >= RAIL_MIN_WIDTH
            val clearance = connectBarClearance(bar, wide)
            if (wide) {
                RailShell(items, activeDestination, onSelect, chrome, navColors, clearance, pages)
            } else {
                BarShell(items, activeDestination, onSelect, chrome, navColors, clearance, pages)
            }
            ShellConnectOverlay(bar, session.store, wide, chrome.windowInsets, connect.cast) { titleId ->
                Usage.picked("connect")
                Usage.opening(titleId)
                openPage(backStack, QuayRoute.TitleDetail(titleId))
            }
        }
    }
}

/**
 * The back stack, starting where [uiState] says the app last stood (or on Home), and kept up to date in it.
 */
@Composable
private fun rememberKeptBackStack(
    uiState: UiStateKeeper?,
    session: QuaySession,
    forwardHistory: ForwardHistory?,
): NavBackStack<NavKey> {
    val initialStack = remember(uiState) { uiState?.initialStack ?: listOf(QuayRoute.Home) }
    val backStack = rememberNavBackStack(QuayRouteSavedStateConfig, *initialStack.toTypedArray())
    if (uiState != null) {
        // Titles deleted since the last run don't come back as pages, nor as pages to go forward to.
        LaunchedEffect(uiState) {
            val restored = initialStack.filterIsInstance<QuayRoute.TitleDetail>().map { it.titleId }
            dropMissingTitles(session.store, backStack, restored, forwardHistory)
        }
        KeepUiState(uiState, backStack)
    }
    return backStack
}

/**
 * Pages fill the whole window, under the rail and any cutout beside it, and keep their content clear of both
 * through [LocalPagePadding], and of the Connect bar by [bottomClearance]. The rail has no surface: [RailScrim]
 * blurs and darkens the pages from the window's edge to keep it readable. The rail and its scrim wear [navColors],
 * the top page's colours, and the pages their own.
 */
@Composable
internal fun RailShell(
    items: List<NavItem>,
    active: TopLevelDestination,
    onSelect: (NavItem) -> Unit,
    chrome: ShellChrome,
    navColors: EasedScheme? = null,
    bottomClearance: Dp = 0.dp,
    pages: @Composable () -> Unit,
) {
    val background = MaterialTheme.colorScheme.background
    val density = LocalDensity.current
    val insets = chrome.windowInsets
    val ime = chrome.imeInsets
    val pagePadding = remember(insets, ime, density, bottomClearance) {
        RailPagePadding(insets, density, QuayRail.Width, bottomClearance, ime)
    }
    val haze = rememberHazeState()
    // On a TV the rail's scrim doesn't blur the pages, so they needn't be recorded for it either.
    val blurSource = if (LocalTvMode.current) Modifier else Modifier.hazeSource(haze)
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalPagePadding provides pagePadding) {
            Surface(chrome.contentModifier.fillMaxSize().then(blurSource), color = background, content = pages)
        }
        RailScrim(haze, { navColors?.scheme?.background ?: background }, insets)
        SchemeTheme(navColors) {
            val colors = MaterialTheme.colorScheme
            val itemColors = NavigationRailItemDefaults.colors(
                selectedIconColor = colors.onPrimary,
                selectedTextColor = colors.primary,
                indicatorColor = colors.primary,
            )

            @Composable
            fun Item(item: NavItem) = NavigationRailItem(
                selected = active == item.destination,
                onClick = { onSelect(item) },
                icon = item.icon,
                modifier = Modifier.tvRailItem(open = active == item.destination),
                label = { Text(quayString(item.label)) },
                colors = itemColors,
            )
            QuayNavigationRail(
                insets = insets,
                // Taps between the items stop at the rail rather than reaching a card that scrolled under it.
                modifier = chrome.railModifier.blockPointerInput().tvRailFocus(),
                topPadding = chrome.railTopPadding,
                mainItems = { items.filter { it.destination != TopLevelDestination.ACCOUNT }.forEach { Item(it) } },
                account = { items.filter { it.destination == TopLevelDestination.ACCOUNT }.forEach { Item(it) } },
            )
        }
    }
}

/**
 * Phones upright: pages fill the whole window, under Material's navigation bar on the bottom inset, and keep their
 * content clear of it, and of the Connect bar above it by [bottomClearance], through [LocalPagePadding]. Like the
 * rail, the bar has no surface: [BarScrim] keeps it readable over whatever scrolls beneath. The bar and its scrim
 * wear [navColors], the top page's colours, and the pages their own.
 */
@Composable
internal fun BarShell(
    items: List<NavItem>,
    active: TopLevelDestination,
    onSelect: (NavItem) -> Unit,
    chrome: ShellChrome,
    navColors: EasedScheme? = null,
    bottomClearance: Dp = 0.dp,
    pages: @Composable () -> Unit,
) {
    val background = MaterialTheme.colorScheme.background
    val density = LocalDensity.current
    val insets = chrome.windowInsets
    val ime = chrome.imeInsets
    // A page's content ends above the bar and the Connect bar on it, or above the keyboard where that rises higher.
    val pageInsets = remember(insets) {
        val bar = insets.only(WindowInsetsSides.Bottom).add(WindowInsets(bottom = NavigationBarHeight))
        insets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top).union(bar)
    }
    val pagePadding = remember(pageInsets, ime, density, bottomClearance) {
        RailPagePadding(pageInsets, density, 0.dp, bottomClearance, ime)
    }
    val haze = rememberHazeState()
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalPagePadding provides pagePadding) {
            Surface(chrome.contentModifier.fillMaxSize().hazeSource(haze), color = background, content = pages)
        }
        BarScrim(haze, { navColors?.scheme?.background ?: background }, insets, NavigationBarHeight)
        SchemeTheme(navColors) {
            val colors = MaterialTheme.colorScheme
            val itemColors = NavigationBarItemDefaults.colors(
                selectedIconColor = colors.onPrimary,
                selectedTextColor = colors.primary,
                indicatorColor = colors.primary,
            )
            NavigationBar(
                modifier = Modifier.align(Alignment.BottomCenter),
                containerColor = Color.Transparent,
                tonalElevation = 0.dp,
                windowInsets = insets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            ) {
                for (item in items) {
                    NavigationBarItem(
                        selected = active == item.destination,
                        onClick = { onSelect(item) },
                        icon = item.icon,
                        label = { Text(quayString(item.label)) },
                        colors = itemColors,
                    )
                }
            }
        }
    }
}

private fun navItems(downloads: Boolean, avatarUrl: String?): List<NavItem> = listOfNotNull(
    NavItem(TopLevelDestination.HOME, QuayRoute.Home, Res.string.nav_home) {
        Icon(Icons.Rounded.Home, contentDescription = null)
    },
    NavItem(TopLevelDestination.SEARCH, QuayRoute.Search, Res.string.nav_search) {
        Icon(Icons.Rounded.Search, contentDescription = null)
    },
    NavItem(TopLevelDestination.DOWNLOADS, QuayRoute.Downloads, Res.string.nav_downloads) {
        Icon(Icons.Rounded.Download, contentDescription = null)
    }.takeIf { downloads },
    NavItem(TopLevelDestination.ACCOUNT, QuayRoute.Account, Res.string.nav_account) {
        AccountNavigationIcon(avatarUrl)
    },
)

/** Takes every pointer event over this node, so nothing beneath it receives them. */
private fun Modifier.blockPointerInput(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent()
    }
}

/**
 * Connect over the app, when it has one, inside the safe area [insets] (never moved by the keyboard): at the
 * bottom right beside the rail and clear of a cutout or navigation bar at the end, above the bottom bar on phones.
 */
@Composable
internal fun ShellConnectOverlay(
    connect: ConnectHost?,
    store: ProfileSyncStore?,
    wide: Boolean,
    insets: WindowInsets,
    cast: ConnectCastTargets? = null,
    onOpenTitle: ((titleId: String) -> Unit)? = null,
) {
    if (connect == null) return
    if (wide) {
        ConnectOverlay(
            connect,
            store,
            wide = true,
            modifier = Modifier.windowInsetsPadding(
                insets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            )
                .padding(start = QuayRail.Width),
            cast = cast,
            onOpenTitle = onOpenTitle,
        )
    } else {
        ConnectOverlay(
            connect,
            store,
            wide = false,
            barBottom = NavigationBarHeight + insets.asPaddingValues().calculateBottomPadding(),
            cast = cast,
            onOpenTitle = onOpenTitle,
        )
    }
}

/** The app's Quay Connect, when it has one, and what else its bar lists to cast to. */
@Immutable
internal data class ShellConnect(val host: ConnectHost? = null, val cast: ConnectCastTargets? = null)

/** Material 3's navigation bar, which the mini player sits on. */
private val NavigationBarHeight = 80.dp

/** The photo of [profileId], the profile open, once the server said so; null without one. */
@Composable
fun rememberAccountAvatar(profileId: ProfileId, platform: QuayPlatformBridge): String? {
    var avatarUrl by remember(profileId, platform) { mutableStateOf<String?>(null) }
    LaunchedEffect(profileId, platform) {
        avatarUrl = try {
            platform.withApi { client ->
                val response = client.auth.getMe()
                if (response.success) response.body().avatarUrl?.takeIf { it.startsWith("https://") } else null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // An older server or offline session can still show the default avatar.
        }
    }
    return avatarUrl
}

/** Account's icon in the rail and the bottom bar: the profile's photo, or a plain icon without one that loads. */
@Composable
internal fun AccountNavigationIcon(avatarUrl: String?) {
    if (avatarUrl == null) {
        Icon(Icons.Rounded.AccountCircle, contentDescription = null)
    } else {
        ArtworkImage(
            model = avatarUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(24.dp).clip(CircleShape),
            fallback = rememberVectorPainter(Icons.Rounded.AccountCircle),
            // As Icon tints the icons beside it.
            fallbackTint = LocalContentColor.current,
        )
    }
}

/** What cards knew of the titles opened from them, so a title's page has its name and artwork from the first frame. */
private class OpenedTitles {
    private val summaries = mutableMapOf<String, TitleSummary>()

    /** Keeps [title] for its page, and returns its ID. */
    fun keep(title: TitleSummary): String = title.id.value.also { summaries[it] = title }

    /** What is known of the title with this [id]: from its card, or because Home's [library] has it loaded. */
    fun summary(id: String, library: HomeLibrary): TitleSummary? =
        summaries[id] ?: library.titles.itemSnapshotList.items.firstOrNull { it.id.value == id }
}

@Composable
private fun QuayNavHost(
    backStack: androidx.navigation3.runtime.NavBackStack<NavKey>,
    forwardHistory: ForwardHistory?,
    onSwipe: (PageSwipe?) -> Unit,
    library: HomeLibrary,
    session: QuaySession,
    platform: QuayPlatformBridge,
    searchFocusRequest: Int = 0,
    onSearchFocus: () -> Unit = {},
    uiState: UiStateKeeper? = null,
) {
    val goBack: () -> Unit = { if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) }
    val goHome: () -> Unit = { switchTab(backStack, QuayRoute.Home) }
    val backFrom: (QuayRoute) -> Unit = { route -> if (backStack.lastOrNull() == route) goBack() }
    val opened = remember { OpenedTitles() }
    PageStack(
        backStack = backStack,
        onBack = goBack,
        forward = forwardHistory,
        onSwipe = onSwipe,
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        entryProvider = entryProvider {
            val openTitle: (String) -> Unit = { id ->
                Usage.opening(id)
                openPage(backStack, QuayRoute.TitleDetail(id))
            }
            val openSummary: (TitleSummary) -> Unit = { openTitle(opened.keep(it)) }
            val openCategory: (String, String) -> Unit = { title, source ->
                openPage(backStack, QuayRoute.CategoryList(title, source))
            }
            entry<QuayRoute.Home> { route ->
                PageMemoryOf(uiState, route) {
                    SharedHomeScreen(
                        library = library,
                        store = session.store,
                        platform = platform,
                        onSelectTitle = openTitle,
                        onOpenCategory = openCategory,
                        onOpenSummary = openSummary,
                    )
                }
            }
            entry<QuayRoute.CategoryList> { route ->
                PageMemoryOf(uiState, route) {
                    SharedCategoryScreen(
                        title = route.title,
                        source = route.source,
                        store = session.store,
                        platform = platform,
                        onOpenTitle = openTitle,
                        onBack = { backFrom(route) },
                        onOpenSummary = openSummary,
                    )
                }
            }
            entry<QuayRoute.Search> { route ->
                PageMemoryOf(uiState, route) {
                    SharedSearchScreen(
                        platform,
                        onOpenTitle = openTitle,
                        focusRequest = whenSearchIsVisible(searchFocusRequest),
                        onSearchFocus = onSearchFocus,
                        store = session.store,
                    )
                }
            }
            entry<QuayRoute.Downloads> { route ->
                // A download is a file on this device: it plays here, never on the active device elsewhere.
                PageMemoryOf(uiState, route) {
                    SharedDownloadsScreen(session.store, platform.local, onOpenTitle = openTitle)
                }
            }
            entry<QuayRoute.Account> { route ->
                PageMemoryOf(uiState, route) {
                    AccountPage(session, goHome) { openPage(backStack, QuayRoute.Settings) }
                }
            }
            entry<QuayRoute.Settings> { route ->
                PageMemoryOf(uiState, route) {
                    SharedSettingsScreen(
                        session.profiles,
                        onBack = { backFrom(route) },
                        session = session,
                        platform = platform,
                    )
                }
            }
            entry<QuayRoute.TitleDetail> { route ->
                // A title's page wears its own colours, whatever is on top of it or under it.
                PageMemoryOf(uiState, route) {
                    TitleTheme(LocalTitleThemes.current?.scheme(route.titleId)) {
                        SharedTitleScreen(
                            titleId = route.titleId,
                            summary = opened.summary(route.titleId, library),
                            store = session.store,
                            library = session.library,
                            platform = platform,
                            onOpenTitle = openTitle,
                            onBack = { backFrom(route) },
                        )
                    }
                }
            }
        },
    )
}

/** Back on a TV where no page is over a destination: to Home, on Home to the [rail], and only there out of the app. */
@Composable
private fun TvBackToRail(backStack: NavBackStack<NavKey>, rail: TvRail) {
    val atHome = backStack.firstOrNull() == QuayRoute.Home
    TvSidebarBackHandler(backStack.size == 1, atHome, rail.hasFocus, LocalTvPlayerDock.current) {
        if (atHome) rail.enter() else switchTab(backStack, QuayRoute.Home)
    }
}

/**
 * OK in the rail on the destination that is open leads into its [page], as on Android TV: to Search's field
 * ([onSearch]), or else to the item that last had focus.
 */
private fun TvFocusHost.enterPage(page: QuayRoute, onSearch: () -> Unit) {
    if (page == QuayRoute.Search) onSearch() else restorePage?.invoke()
}

/** Who is watching. A TV's remote always comes back to the open profile, not to the tile it was on last. */
@Composable
private fun AccountPage(session: QuaySession, goHome: () -> Unit, onSettings: () -> Unit) {
    CompositionLocalProvider(LocalTvFocusMemory provides null) {
        SharedProfilePickerScreen(
            profiles = session.profiles.choices,
            open = session.open,
            onPick = { if (it == session.open) goHome() else session.profiles.actions.pick(it) },
            onAdd = session.profiles.actions::add,
            onSettings = onSettings,
        )
    }
}

@Composable
private fun whenSearchIsVisible(request: Int): Int = if (LocalPageSettled.current) request else 0

/**
 * Opens [page] over the top of [backStack], unless it is the top already: a second click on a card that lands before
 * its page covers it opens nothing more. The same page twice in a row would compose twice under one key.
 */
internal fun openPage(backStack: MutableList<NavKey>, page: NavKey) {
    if (backStack.lastOrNull() != page) backStack.add(page)
}

private fun switchTab(backStack: MutableList<NavKey>, destination: QuayRoute) {
    backStack.clear()
    backStack.add(destination)
}
