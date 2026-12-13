package quay.ui.shared

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    applyTheme: Boolean = true,
    titleContent: @Composable (String) -> Unit = { titleId -> PlaceholderPane(title = titleId) },
    accountContent: @Composable () -> Unit = {
        PlaceholderPane(title = stringResource(Res.string.nav_account))
    },
) {
    val homeState by homeViewModel.uiState.collectAsStateWithLifecycle()
    val content: @Composable () -> Unit = {
        QuayAppContent(
            homeState = homeState,
            onSelectFilter = homeViewModel::selectFilter,
            titleContent = titleContent,
            accountContent = accountContent,
            modifier = modifier,
        )
    }
    if (applyTheme) {
        QuayTheme(content = content)
    } else {
        content()
    }
}

@Composable
private fun QuayAppContent(
    homeState: HomeUiState,
    onSelectFilter: (LibraryFilter) -> Unit,
    modifier: Modifier = Modifier,
    titleContent: @Composable (String) -> Unit,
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

    NavigationSuiteScaffold(
        modifier = modifier.fillMaxSize(),
        navigationSuiteItems = {
            item(
                selected = activeDestination == TopLevelDestination.HOME,
                onClick = { switchTab(backStack, QuayRoute.Home) },
                icon = { Icon(Icons.Filled.Home, contentDescription = null) },
                label = { Text(stringResource(Res.string.nav_home)) },
            )
            item(
                selected = activeDestination == TopLevelDestination.SEARCH,
                onClick = { switchTab(backStack, QuayRoute.Search) },
                icon = { Icon(Icons.Filled.Search, contentDescription = null) },
                label = { Text(stringResource(Res.string.nav_search)) },
            )
            item(
                selected = activeDestination == TopLevelDestination.DOWNLOADS,
                onClick = { switchTab(backStack, QuayRoute.Downloads) },
                icon = { Icon(Icons.Filled.Download, contentDescription = null) },
                label = { Text(stringResource(Res.string.nav_downloads)) },
            )
            item(
                selected = activeDestination == TopLevelDestination.ACCOUNT,
                onClick = { switchTab(backStack, QuayRoute.Account) },
                icon = { Icon(Icons.Filled.AccountCircle, contentDescription = null) },
                label = { Text(stringResource(Res.string.nav_account)) },
            )
        },
    ) {
        Surface(
            modifier = Modifier.fillMaxSize().statusBarsPadding(),
            color = MaterialTheme.colorScheme.background,
        ) {
            NavDisplay(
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
                        HomeScreen(
                            state = homeState,
                            onSelectFilter = onSelectFilter,
                            onSelectTitle = { id -> backStack.add(QuayRoute.TitleDetail(id)) },
                        )
                    }
                    entry<QuayRoute.Search> {
                        PlaceholderPane(title = stringResource(Res.string.search_placeholder))
                    }
                    entry<QuayRoute.Downloads> {
                        PlaceholderPane(title = stringResource(Res.string.downloads_empty))
                    }
                    entry<QuayRoute.Account> { accountContent() }
                    entry<QuayRoute.TitleDetail> { route ->
                        titleContent(route.titleId)
                    }
                },
            )
        }
    }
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
        modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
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

        if (state.titles.isEmpty()) {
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
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(state.titles, key = { it.id.value }) { title ->
                    Surface(
                        onClick = { onSelectTitle(title.id.value) },
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Text(
                            text = title.name.resolve("en", fallback = title.originalTitle),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaceholderPane(title: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
