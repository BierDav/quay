package quay.ui.shared

import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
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
import quay.data.model.TitleSummary
import quay.ui.resources.Res
import quay.ui.resources.downloads_empty
import quay.ui.resources.home_empty_body
import quay.ui.resources.home_empty_title
import quay.ui.resources.nav_account
import quay.ui.resources.nav_downloads
import quay.ui.resources.nav_home
import quay.ui.resources.nav_search
import quay.ui.resources.search_placeholder
import quay.ui.shared.home.HomeUiState
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.home.LibraryFilter
import quay.ui.shared.navigation.QuayRoute
import quay.ui.shared.navigation.TopLevelDestination
import quay.ui.theme.QuayTheme

private val QuayRouteSavedStateConfig = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(QuayRoute.Home::class, QuayRoute.Home.serializer())
            subclass(QuayRoute.Search::class, QuayRoute.Search.serializer())
            subclass(QuayRoute.Downloads::class, QuayRoute.Downloads.serializer())
            subclass(QuayRoute.Account::class, QuayRoute.Account.serializer())
            subclass(QuayRoute.TitleDetail::class, QuayRoute.TitleDetail.serializer())
        }
    }
}

@Composable
fun QuayApp(
    homeViewModel: HomeViewModel,
    modifier: Modifier = Modifier,
    railModifier: Modifier = Modifier,
    applyTheme: Boolean = true,
    rightRailInLandscape: Boolean = false,
    railWidth: Dp? = null,
    railTopPadding: Dp = 0.dp,
    homeContent: (@Composable (HomeUiState, (String) -> Unit) -> Unit)? = null,
    titleContent: @Composable (String, TitleSummary?, (String) -> Unit, () -> Unit) -> Unit = { titleId, title, _, _ ->
        PlaceholderPane(title = title?.originalTitle ?: titleId)
    },
    searchContent: @Composable ((String) -> Unit) -> Unit = {
        PlaceholderPane(title = stringResource(Res.string.search_placeholder))
    },
    downloadsContent: @Composable ((String) -> Unit) -> Unit = {
        PlaceholderPane(title = stringResource(Res.string.downloads_empty))
    },
    accountContent: @Composable () -> Unit = {
        PlaceholderPane(title = stringResource(Res.string.nav_account))
    },
) {
    val homeState by homeViewModel.uiState.collectAsStateWithLifecycle()
    val content: @Composable () -> Unit = {
        QuayAppContent(
            homeState = homeState,
            onSelectFilter = homeViewModel::selectFilter,
            homeContent = homeContent,
            titleContent = titleContent,
            searchContent = searchContent,
            downloadsContent = downloadsContent,
            accountContent = accountContent,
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
    onSelectFilter: (LibraryFilter) -> Unit,
    homeContent: (@Composable (HomeUiState, (String) -> Unit) -> Unit)?,
    titleContent: @Composable (String, TitleSummary?, (String) -> Unit, () -> Unit) -> Unit,
    searchContent: @Composable ((String) -> Unit) -> Unit,
    downloadsContent: @Composable ((String) -> Unit) -> Unit,
    rightRailInLandscape: Boolean,
    railWidth: Dp?,
    railTopPadding: Dp,
    modifier: Modifier = Modifier,
    railModifier: Modifier = Modifier,
    accountContent: @Composable () -> Unit,
) {
    val backStack = rememberNavBackStack(QuayRouteSavedStateConfig, QuayRoute.Home)
    val currentRoute = (backStack.lastOrNull() as? QuayRoute) ?: QuayRoute.Home
    val activeDestination = when (currentRoute) {
        QuayRoute.Home, is QuayRoute.TitleDetail -> TopLevelDestination.HOME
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
                    onSelectFilter = onSelectFilter,
                    homeContent = homeContent,
                    titleContent = titleContent,
                    searchContent = searchContent,
                    downloadsContent = downloadsContent,
                    accountContent = accountContent,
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
                onSelectFilter = onSelectFilter,
                homeContent = homeContent,
                titleContent = titleContent,
                searchContent = searchContent,
                downloadsContent = downloadsContent,
                accountContent = accountContent,
                onPageBackground = { pageBackground = it },
            )
        }
    }
}

@Composable
private fun QuayNavHost(
    backStack: androidx.navigation3.runtime.NavBackStack<NavKey>,
    homeState: HomeUiState,
    onSelectFilter: (LibraryFilter) -> Unit,
    homeContent: (@Composable (HomeUiState, (String) -> Unit) -> Unit)?,
    titleContent: @Composable (String, TitleSummary?, (String) -> Unit, () -> Unit) -> Unit,
    searchContent: @Composable ((String) -> Unit) -> Unit,
    downloadsContent: @Composable ((String) -> Unit) -> Unit,
    accountContent: @Composable () -> Unit,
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
                    entry<QuayRoute.Home> {
                        if (homeContent != null) {
                            homeContent(homeState) { id -> backStack.add(QuayRoute.TitleDetail(id)) }
                        } else {
                            HomeScreen(
                                state = homeState,
                                onSelectFilter = onSelectFilter,
                                onSelectTitle = { id -> backStack.add(QuayRoute.TitleDetail(id)) },
                            )
                        }
                    }
                    entry<QuayRoute.Search> {
                        searchContent { id -> backStack.add(QuayRoute.TitleDetail(id)) }
                    }
                    entry<QuayRoute.Downloads> {
                        downloadsContent { id -> backStack.add(QuayRoute.TitleDetail(id)) }
                    }
                    entry<QuayRoute.Account> {
                        Box(
                            Modifier.fillMaxSize()
                                .statusBarsPadding()
                                .windowInsetsPadding(
                                    WindowInsets.safeDrawing.only(
                                        WindowInsetsSides.End + WindowInsetsSides.Bottom,
                                    ),
                                ),
                        ) { accountContent() }
                    }
                    entry<QuayRoute.TitleDetail> { route ->
                        val summary = homeState.titles.firstOrNull { it.id.value == route.titleId }
                        titleContent(
                            route.titleId,
                            summary,
                            { nextId -> backStack.add(QuayRoute.TitleDetail(nextId)) },
                        ) {
                            if (backStack.lastOrNull() == route) {
                                backStack.removeAt(backStack.lastIndex)
                            }
                        }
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

@Composable
private fun HomeScreen(
    state: HomeUiState,
    onSelectFilter: (LibraryFilter) -> Unit,
    onSelectTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom))
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 4.dp),
        ) {
            items(LibraryFilter.entries) { filter ->
                FilterChip(
                    selected = state.filter == filter,
                    onClick = { onSelectFilter(filter) },
                    label = { Text(filter.name.lowercase().replaceFirstChar { it.uppercase() }) },
                )
            }
        }

        if (state.isLoading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator()
            }
        } else if (state.titles.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(Res.string.home_empty_title),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        text = stringResource(Res.string.home_empty_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(152.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(state.titles, key = { it.id.value }) { title ->
                    val name = title.name.resolve("en", fallback = title.originalTitle)
                    val thumbShape = RoundedCornerShape(20.dp)
                    Column(
                        modifier = Modifier
                            .clip(thumbShape)
                            .clickable { onSelectTitle(title.id.value) },
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TitleArtwork(
                            title = title,
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(16f / 10f)
                                .clip(thumbShape)
                                .border(1.dp, Color.White.copy(alpha = 0.14f), thumbShape),
                            shape = thumbShape,
                        )
                        Column(Modifier.padding(horizontal = 4.dp)) {
                            Text(
                                text = name,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            title.year?.let { year ->
                                Text(
                                    text = year.toString(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaceholderPane(title: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxSize().statusBarsPadding().padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
