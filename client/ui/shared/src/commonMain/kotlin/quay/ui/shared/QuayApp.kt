package quay.ui.shared

import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import androidx.savedstate.serialization.SavedStateConfiguration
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
    applyTheme: Boolean = true,
    rightRailInLandscape: Boolean = false,
    railWidth: Dp? = null,
    railTopPadding: Dp = 0.dp,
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
        )
    }
    if (applyTheme) {
        QuayTheme(content = content)
    } else {
        content()
    }
}

@Suppress("CompositionLocalAllowlist") // Pages publish their dynamic background color to the navigation chrome.
val LocalPageBackgroundSetter = staticCompositionLocalOf<(Color?) -> Unit> { {} }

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
) {
    val backStack = rememberNavBackStack(QuayRouteSavedStateConfig, QuayRoute.Home)
    val currentRoute = (backStack.lastOrNull() as? QuayRoute) ?: QuayRoute.Home
    val activeDestination = when (currentRoute) {
        QuayRoute.Home, is QuayRoute.TitleDetail, is QuayRoute.CategoryList -> TopLevelDestination.HOME
        QuayRoute.Search -> TopLevelDestination.SEARCH
        QuayRoute.Downloads -> TopLevelDestination.DOWNLOADS
        QuayRoute.Account -> TopLevelDestination.ACCOUNT
    }

    var pageBackground by remember { mutableStateOf<Color?>(null) }
    val targetBackground = if (currentRoute is QuayRoute.TitleDetail && pageBackground != null) {
        pageBackground!!
    } else {
        MaterialTheme.colorScheme.background
    }
    val animatedBackground by animateColorAsState(
        targetValue = targetBackground,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "nav-background",
    )

    val windowSize = LocalWindowInfo.current.containerSize
    val landscapeRail = rightRailInLandscape && windowSize.width > windowSize.height
    val motion = MaterialTheme.motionScheme
    if (railWidth != null) {
        Row(modifier = modifier.fillMaxSize()) {
            NavigationRail(
                modifier = railModifier.width(railWidth).fillMaxHeight(),
                containerColor = animatedBackground,
            ) {
                if (railTopPadding > 0.dp) {
                    Spacer(Modifier.height(railTopPadding))
                }
                NavigationRailItem(
                    selected = activeDestination == TopLevelDestination.HOME,
                    onClick = { switchTab(backStack, QuayRoute.Home) },
                    icon = { Icon(Icons.Rounded.Home, contentDescription = null) },
                    label = { Text(stringResource(Res.string.nav_home)) },
                )
                NavigationRailItem(
                    selected = activeDestination == TopLevelDestination.SEARCH,
                    onClick = { switchTab(backStack, QuayRoute.Search) },
                    icon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    label = { Text(stringResource(Res.string.nav_search)) },
                )
                NavigationRailItem(
                    selected = activeDestination == TopLevelDestination.DOWNLOADS,
                    onClick = { switchTab(backStack, QuayRoute.Downloads) },
                    icon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                    label = { Text(stringResource(Res.string.nav_downloads)) },
                )
                NavigationRailItem(
                    selected = activeDestination == TopLevelDestination.ACCOUNT,
                    onClick = { switchTab(backStack, QuayRoute.Account) },
                    icon = { Icon(Icons.Rounded.AccountCircle, contentDescription = null) },
                    label = { Text(stringResource(Res.string.nav_account)) },
                )
            }
            Surface(
                modifier = Modifier.weight(1f).fillMaxSize(),
                color = animatedBackground,
            ) {
                QuayNavHost(
                    backStack = backStack,
                    homeState = homeState,
                    session = session,
                    platform = platform,
                    onSignOut = onSignOut,
                    onPageBackground = { pageBackground = it },
                )
            }
        }
        return
    }

    NavigationSuiteScaffold(
        modifier = modifier.fillMaxSize(),
        layoutType = quayNavigationType(rightRailInLandscape, landscapeRail),
        containerColor = animatedBackground,
        navigationSuiteColors = NavigationSuiteDefaults.colors(
            navigationBarContainerColor = animatedBackground,
            navigationRailContainerColor = animatedBackground,
        ),
        navigationSuiteItems = {
            item(
                selected = activeDestination == TopLevelDestination.HOME,
                onClick = { switchTab(backStack, QuayRoute.Home) },
                icon = { Icon(Icons.Rounded.Home, contentDescription = null) },
                label = { Text(stringResource(Res.string.nav_home)) },
            )
            item(
                selected = activeDestination == TopLevelDestination.SEARCH,
                onClick = { switchTab(backStack, QuayRoute.Search) },
                icon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                label = { Text(stringResource(Res.string.nav_search)) },
            )
            item(
                selected = activeDestination == TopLevelDestination.DOWNLOADS,
                onClick = { switchTab(backStack, QuayRoute.Downloads) },
                icon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                label = { Text(stringResource(Res.string.nav_downloads)) },
            )
            item(
                selected = activeDestination == TopLevelDestination.ACCOUNT,
                onClick = { switchTab(backStack, QuayRoute.Account) },
                icon = { Icon(Icons.Rounded.AccountCircle, contentDescription = null) },
                label = { Text(stringResource(Res.string.nav_account)) },
            )
        },
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = animatedBackground,
        ) {
            QuayNavHost(
                backStack = backStack,
                homeState = homeState,
                session = session,
                platform = platform,
                onSignOut = onSignOut,
                onPageBackground = { pageBackground = it },
            )
        }
    }
}

@Composable
private fun QuayNavHost(
    backStack: androidx.navigation3.runtime.NavBackStack<NavKey>,
    homeState: HomeUiState,
    session: QuaySession,
    platform: QuayPlatformBridge,
    onSignOut: () -> Unit,
    onPageBackground: (Color?) -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    SharedTransitionLayout {
        CompositionLocalProvider(
            LocalArtworkTransition provides this,
            LocalPageBackgroundSetter provides onPageBackground,
        ) {
            NavDisplay(
                sharedTransitionScope = this,
                transitionSpec = {
                    fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                },
                popTransitionSpec = {
                    fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                },
                predictivePopTransitionSpec = {
                    fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                },
                backStack = backStack,
                onBack = {
                    if (backStack.size > 1) {
                        backStack.removeAt(backStack.lastIndex)
                    }
                },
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
                        SharedHomeScreen(
                            homeState = homeState,
                            store = session.store,
                            platform = platform,
                            onSelectTitle = openTitle,
                            onOpenCategory = openCategory,
                        )
                    }
                    entry<QuayRoute.CategoryList> { route ->
                        SharedCategoryScreen(
                            title = route.title,
                            source = route.source,
                            libraryTitles = homeState.titles,
                            store = session.store,
                            platform = platform,
                            onOpenTitle = openTitle,
                            onBack = {
                                if (backStack.lastOrNull() == route) {
                                    backStack.removeAt(backStack.lastIndex)
                                }
                            },
                        )
                    }
                    entry<QuayRoute.Search> {
                        SharedSearchScreen(platform, onOpenTitle = openTitle)
                    }
                    entry<QuayRoute.Downloads> {
                        SharedDownloadsScreen(session.store, platform, onOpenTitle = openTitle)
                    }
                    entry<QuayRoute.Account> {
                        SharedAccountScreen(session, platform, onSignOut)
                    }
                    entry<QuayRoute.TitleDetail> { route ->
                        SharedTitleScreen(
                            titleId = route.titleId,
                            summary = homeState.titles.firstOrNull { it.id.value == route.titleId },
                            store = session.store,
                            library = session.library,
                            platform = platform,
                            onOpenTitle = openTitle,
                            onBack = {
                                if (backStack.lastOrNull() == route) {
                                    backStack.removeAt(backStack.lastIndex)
                                }
                            },
                        )
                    }
                },
            )
        }
    }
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
