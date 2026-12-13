package quay.ui.shared.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.repository.LibraryRepository

enum class LibraryFilter {
    ALL,
    MOVIES,
    SHOWS,
}

data class HomeUiState(
    val filter: LibraryFilter = LibraryFilter.ALL,
    val titles: List<TitleSummary> = emptyList(),
    val isLoading: Boolean = true,
)

class HomeViewModel(libraryRepository: LibraryRepository) : ViewModel() {
    private val selectedFilter = MutableStateFlow(LibraryFilter.ALL)

    val uiState: StateFlow<HomeUiState> = combine(
        selectedFilter,
        libraryRepository.watchLibrary(),
    ) { filter, titles ->
        val filtered = when (filter) {
            LibraryFilter.ALL -> titles
            LibraryFilter.MOVIES -> titles.filter { it.kind == TitleKind.MOVIE }
            LibraryFilter.SHOWS -> titles.filter { it.kind == TitleKind.SHOW }
        }
        HomeUiState(
            filter = filter,
            titles = filtered,
            isLoading = false,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState(),
    )

    fun selectFilter(filter: LibraryFilter) {
        selectedFilter.value = filter
    }
}
