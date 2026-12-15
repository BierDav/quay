package quay.ui.shared

import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import androidx.savedstate.serialization.SavedStateConfiguration
import coil3.compose.SubcomposeAsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import org.jetbrains.compose.resources.stringResource
import quay.ui.resources.Res
import quay.ui.resources.nav_account
import quay.ui.resources.nav_downloads
import quay.ui.resources.nav_home
import quay.ui.resources.nav_search
import quay.ui.shared.home.HomeUiState
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.navigation.QuayRoute
import quay.ui.shared.navigation.TopLevelDestination
import quay.ui.shared.screens.LocalRailArtwork
import quay.ui.shared.screens.RailArtwork
import quay.ui.shared.screens.RailArtworkBackdrop
import quay.ui.shared.screens.SharedAccountScreen
import quay.ui.shared.screens.SharedCategoryScreen
import quay.ui.shared.screens.SharedDownloadsScreen
import quay.ui.shared.screens.SharedHomeScreen
import quay.ui.shared.screens.SharedSearchScreen
import quay.ui.shared.screens.SharedTitleScreen
import quay.ui.theme.QuayTheme

private val QuayRouteSavedStateConfig = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(QuayRoute.Home::class, QuayRoute.Home.serializer())
            subclass(QuayRoute.Search::class, QuayRoute.Search.serializer())
            subclass(QuayRoute.Downloads::class, QuayRoute.Downloads.serializer())
            subclass(QuayRoute.Account::class, QuayRoute.Account.serializer())
            subclass(QuayRoute.TitleDetail::class, QuayRoute.TitleDetail.serializer())
            subclass(QuayRoute.CategoryList::class, QuayRoute.CategoryList.serializer())
        }
    }
}

/**
 * The phone, tablet and macOS app shell: one navigation model and one set of shared screens. Platforms only
 * choose the navigation chrome (bottom bar, side rail, macOS rail) and implement [QuayPlatformBridge].
 */
@Composable
fun QuayApp(
    homeViewModel: HomeViewModel,
    session: QuaySession,
    platform: QuayPlatformBridge,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    railModifier: Modifier = Modifier,
    desktopContentModifier: Modifier = Modifier,
    applyTheme: Boolean = true,
    rightRailInLandscape: Boolean = false,
    railWidth: Dp? = null,
    railTopPadding: Dp = 0.dp,
    searchRequests: Flow<Unit>? = null,
) {
    val homeState by homeViewModel.uiState.collectAsStateWithLifecycle()
    val content: @Composable () -> Unit = {
        QuayAppContent(
            homeState = homeState,
            session = session,
            platform = platform,
            onSignOut = onSignOut,
            rightRailInLandscape = rightRailInLandscape,
            railWidth = railWidth,
            railTopPadding = railTopPadding,
            railModifier = railModifier,
            modifier = modifier,
            searchRequests = searchRequests,
            desktopContentModifier = desktopContentModifier,
        )
    }
    if (applyTheme) {
        QuayTheme(content = content)
    } else {
        content()
    }
}

@Suppress("LongMethod")
@Composable
private fun QuayAppContent(
    homeState: HomeUiState,
    session: QuaySession,
    platform: QuayPlatformBridge,
    onSignOut: () -> Unit,
    rightRailInLandscape: Boolean,
    railWidth: Dp?,
    railTopPadding: Dp,
    modifier: Modifier = Modifier,
    railModifier: Modifier = Modifier,
    desktopContentModifier: Modifier = Modifier,
    searchRequests: Flow<Unit>? = null,
) {
    val backStack = rememberNavBackStack(QuayRouteSavedStateConfig, QuayRoute.Home)
    var searchFocusRequest by remember { mutableIntStateOf(0) }
    LaunchedEffect(searchRequests) {
        searchRequests?.collect {
            if (backStack.lastOrNull() != QuayRoute.Search) switchTab(backStack, QuayRoute.Search)
            searchFocusRequest++
        }
    }
    val currentRoute = (backStack.lastOrNull() as? QuayRoute) ?: QuayRoute.Home
    val activeDestination = when (backStack.firstOrNull()) {
        QuayRoute.Search -> TopLevelDestination.SEARCH
        QuayRoute.Downloads -> TopLevelDestination.DOWNLOADS
        QuayRoute.Account -> TopLevelDestination.ACCOUNT
        else -> TopLevelDestination.HOME
    }

    val colors = MaterialTheme.colorScheme
    val background = colors.background
    val avatarUrl = rememberAccountAvatar(session, platform)
    val railItemColors = NavigationRailItemDefaults.colors(
        selectedIconColor = colors.onPrimary,
        selectedTextColor = colors.primary,
        indicatorColor = colors.primary,
    )
    val windowSize = LocalWindowInfo.current.containerSize
    val landscapeRail = rightRailInLandscape && windowSize.width > windowSize.height
    if (railWidth != null) {
        val railArtwork = remember(currentRoute) { mutableStateOf<RailArtwork?>(null) }
        val publishRailArtwork: (RailArtwork?) -> Unit = remember(railArtwork) { { railArtwork.value = it } }
        Box(modifier = modifier.fillMaxSize()) {
            Surface(
                modifier = Modifier.padding(start = railWidth).then(desktopContentModifier).fillMaxSize(),
                color = background,
            ) {
                QuayNavHost(
                    backStack = backStack,
                    homeState = homeState,
                    session = session,
                    platform = platform,
                    onSignOut = onSignOut,
                    desktop = true,
                    onRailArtwork = publishRailArtwork,
                    searchFocusRequest = searchFocusRequest,
                    onSearchFocus = { searchFocusRequest = 0 },
                )
            }
            RailArtworkBackdrop(railArtwork.value, background, Modifier.width(railWidth).fillMaxHeight())
            NavigationRail(
                modifier = railModifier.width(railWidth).fillMaxHeight(),
                // The backdrop below already carries the hero's scrim; tinting again would darken the rail
                // past the hero's edge and break the blend.
                containerColor = Color.Transparent,
            ) {
                if (railTopPadding > 0.dp) {
                    Spacer(Modifier.height(railTopPadding))
                }
                NavigationRailItem(
                    colors = railItemColors,
                    selected = activeDestination == TopLevelDestination.HOME,
                    onClick = { switchTab(backStack, QuayRoute.Home) },
                    icon = { Icon(Icons.Rounded.Home, contentDescription = null) },
                    label = { Text(stringResource(Res.string.nav_home)) },
                )
                NavigationRailItem(
                    colors = railItemColors,
                    selected = activeDestination == TopLevelDestination.SEARCH,
                    onClick = { switchTab(backStack, QuayRoute.Search) },
                    icon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    label = { Text(stringResource(Res.string.nav_search)) },
                )
                if (platform.supportsDownloads) {
                    NavigationRailItem(
                        colors = railItemColors,
                        selected = activeDestination == TopLevelDestination.DOWNLOADS,
                        onClick = { switchTab(backStack, QuayRoute.Downloads) },
                        icon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                        label = { Text(stringResource(Res.string.nav_downloads)) },
                    )
                }
                Spacer(Modifier.weight(1f))
                NavigationRailItem(
                    colors = railItemColors,
                    selected = activeDestination == TopLevelDestination.ACCOUNT,
                    onClick = { switchTab(backStack, QuayRoute.Account) },
                    icon = { AccountNavigationIcon(avatarUrl) },
                    label = { Text(stringResource(Res.string.nav_account)) },
                )
                Spacer(Modifier.height(12.dp))
            }
        }
        return
    }

    val suiteItemColors = NavigationSuiteDefaults.itemColors(
        navigationBarItemColors = NavigationBarItemDefaults.colors(
            selectedIconColor = colors.onPrimary,
            selectedTextColor = colors.primary,
            indicatorColor = colors.primary,
        ),
        navigationRailItemColors = railItemColors,
    )
    NavigationSuiteScaffold(
        modifier = modifier.fillMaxSize(),
        layoutType = quayNavigationType(rightRailInLandscape, landscapeRail),
        containerColor = background,
        navigationSuiteColors = NavigationSuiteDefaults.colors(
            navigationBarContainerColor = background,
            navigationRailContainerColor = background,
        ),
        navigationSuiteItems = {
            item(
                colors = suiteItemColors,
                selected = activeDestination == TopLevelDestination.HOME,
                onClick = { switchTab(backStack, QuayRoute.Home) },
                icon = { Icon(Icons.Rounded.Home, contentDescription = null) },
                label = { Text(stringResource(Res.string.nav_home)) },
            )
            item(
                colors = suiteItemColors,
                selected = activeDestination == TopLevelDestination.SEARCH,
                onClick = { switchTab(backStack, QuayRoute.Search) },
                icon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                label = { Text(stringResource(Res.string.nav_search)) },
            )
            if (platform.supportsDownloads) {
                item(
                    colors = suiteItemColors,
                    selected = activeDestination == TopLevelDestination.DOWNLOADS,
                    onClick = { switchTab(backStack, QuayRoute.Downloads) },
                    icon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                    label = { Text(stringResource(Res.string.nav_downloads)) },
                )
            }
            item(
                colors = suiteItemColors,
                selected = activeDestination == TopLevelDestination.ACCOUNT,
                onClick = { switchTab(backStack, QuayRoute.Account) },
                icon = { AccountNavigationIcon(avatarUrl) },
                label = { Text(stringResource(Res.string.nav_account)) },
            )
        },
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = background,
        ) {
            QuayNavHost(
                backStack = backStack,
                homeState = homeState,
                session = session,
                platform = platform,
                onSignOut = onSignOut,
            )
        }
    }
}

@Composable
private fun rememberAccountAvatar(session: QuaySession, platform: QuayPlatformBridge): String? {
    var avatarUrl by remember(session.store.profileId, platform) { mutableStateOf<String?>(null) }
    LaunchedEffect(session.store.profileId, platform) {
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

@Composable
private fun AccountNavigationIcon(avatarUrl: String?) {
    if (avatarUrl == null) {
        Icon(Icons.Rounded.AccountCircle, contentDescription = null)
    } else {
        SubcomposeAsyncImage(
            model = avatarUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(24.dp).clip(CircleShape),
            loading = { Icon(Icons.Rounded.AccountCircle, contentDescription = null) },
            error = { Icon(Icons.Rounded.AccountCircle, contentDescription = null) },
        )
    }
}

@Composable
private fun QuayNavHost(
    backStack: androidx.navigation3.runtime.NavBackStack<NavKey>,
    homeState: HomeUiState,
    session: QuaySession,
    platform: QuayPlatformBridge,
    onSignOut: () -> Unit,
    desktop: Boolean = false,
    onRailArtwork: ((RailArtwork?) -> Unit)? = null,
    searchFocusRequest: Int = 0,
    onSearchFocus: () -> Unit = {},
) {
    val motion = MaterialTheme.motionScheme
    val goBack: () -> Unit = { if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) }
    val backFrom: (QuayRoute) -> Unit = { route -> if (backStack.lastOrNull() == route) goBack() }
    SharedTransitionLayout {
        CompositionLocalProvider(LocalArtworkTransition provides this) {
            NavDisplay(
                sharedTransitionScope = this,
                transitionSpec = {
                    fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                },
                popTransitionSpec = {
                    fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                },
                predictivePopTransitionSpec = {
                    if (desktop) {
                        slideInHorizontally(tween(300, easing = LinearEasing)) { -it / 8 } togetherWith
                            slideOutHorizontally(tween(300, easing = LinearEasing)) { it }
                    } else {
                        fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                    }
                },
                backStack = backStack,
                onBack = goBack,
                entryDecorators = listOf(
                    rememberSaveableStateHolderNavEntryDecorator(),
                    rememberViewModelStoreNavEntryDecorator(),
                ),
                entryProvider = entryProvider {
                    val openTitle: (String) -> Unit = { id -> backStack.add(QuayRoute.TitleDetail(id)) }
                    val openCategory: (String, String) -> Unit = { title, source ->
                        backStack.add(QuayRoute.CategoryList(title, source))
                    }
                    entry<QuayRoute.Home> {
                        ActiveRailArtwork(backStack, QuayRoute.Home, onRailArtwork) {
                            SharedHomeScreen(
                                homeState = homeState,
                                store = session.store,
                                platform = platform,
                                onSelectTitle = openTitle,
                                onOpenCategory = openCategory,
                            )
                        }
                    }
                    entry<QuayRoute.CategoryList> { route ->
                        SharedCategoryScreen(
                            title = route.title,
                            source = route.source,
                            libraryTitles = homeState.titles,
                            store = session.store,
                            platform = platform,
                            onOpenTitle = openTitle,
                            onBack = { backFrom(route) },
                        )
                    }
                    entry<QuayRoute.Search> {
                        SharedSearchScreen(
                            platform,
                            onOpenTitle = openTitle,
                            focusRequest = whenSearchIsVisible(searchFocusRequest),
                            onSearchFocus = onSearchFocus,
                        )
                    }
                    entry<QuayRoute.Downloads> {
                        SharedDownloadsScreen(session.store, platform, onOpenTitle = openTitle)
                    }
                    entry<QuayRoute.Account> {
                        SharedAccountScreen(session, platform, onSignOut)
                    }
                    entry<QuayRoute.TitleDetail> { route ->
                        ActiveRailArtwork(backStack, route, onRailArtwork) {
                            SharedTitleScreen(
                                titleId = route.titleId,
                                summary = homeState.titles.firstOrNull { it.id.value == route.titleId },
                                store = session.store,
                                library = session.library,
                                platform = platform,
                                onOpenTitle = openTitle,
                                onBack = { backFrom(route) },
                            )
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun ActiveRailArtwork(
    backStack: List<NavKey>,
    route: QuayRoute,
    onRailArtwork: ((RailArtwork?) -> Unit)?,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalRailArtwork provides onRailArtwork.takeIf { backStack.lastOrNull() == route }) {
        content()
    }
}

@Composable
private fun whenSearchIsVisible(request: Int): Int {
    val transition = LocalNavAnimatedContentScope.current.transition
    return if (transition.currentState == EnterExitState.Visible && !transition.isRunning) request else 0
}

@Composable
private fun quayNavigationType(usePhoneLayout: Boolean, showRightRail: Boolean): NavigationSuiteType = when {
    showRightRail -> NavigationSuiteType.NavigationRail
    usePhoneLayout -> NavigationSuiteType.NavigationBar
    else -> NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(currentWindowAdaptiveInfo())
}

private fun switchTab(backStack: MutableList<NavKey>, destination: QuayRoute) {
    backStack.clear()
    backStack.add(destination)
}
