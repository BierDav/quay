package quay.ui.shared.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.paging.LoadState
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import quay.data.model.TitleSummary
import quay.data.repository.LibraryRepository

/** How many of the latest titles Home picks its featured ones from while the server suggests none. */
private const val NEWEST = 50

/** The library for Home, kept while the user moves between pages. */
class HomeViewModel(library: LibraryRepository) : ViewModel() {
    val titles: Flow<PagingData<TitleSummary>> = library.watchLibrary().cachedIn(viewModelScope)

    val newest: StateFlow<List<TitleSummary>> = library.watchNewest(NEWEST).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
    )
}

/**
 * This window's [HomeViewModel], the same one for as long as the window is open: it goes on collecting [library], the
 * active profile's, so one made anew with every sign-in would leave the last one collecting for good.
 */
@Composable
fun homeViewModel(library: LibraryRepository): HomeViewModel = viewModel { HomeViewModel(library) }

/**
 * The library as Home shows it.
 *
 * @property titles all of it, the latest added first, loaded as Home's row is scrolled.
 * @property newest the titles added last.
 */
@Stable
class HomeLibrary(val titles: LazyPagingItems<TitleSummary>, val newest: List<TitleSummary>)

/** Observes the library of [viewModel]. */
@Composable
fun rememberHomeLibrary(viewModel: HomeViewModel): HomeLibrary {
    val titles = viewModel.titles.collectAsLazyPagingItems()
    val newest by viewModel.newest.collectAsStateWithLifecycle()
    return remember(titles, newest) { HomeLibrary(titles, newest) }
}

/** Whether the first page is still on its way, so whether there is anything to show isn't known yet. */
val LazyPagingItems<*>.loadingFirstPage: Boolean
    get() = itemCount == 0 && loadState.refresh is LoadState.Loading

/**
 * What is at [place], or null while it loads. Lists read their titles here and not with [LazyPagingItems.get].
 *
 * Paging forgets a place it is asked for while it loads its rows again, as after every sync. If the rows then come back
 * unchanged, nothing is drawn again, nobody asks a second time, and the place stays empty. So an empty place also
 * reads the load state, which has it drawn again, and asked for again, once the rows are there.
 */
fun <T : Any> LazyPagingItems<T>.at(place: Int): T? = this[place] ?: loadState.refresh.let { this[place] }
