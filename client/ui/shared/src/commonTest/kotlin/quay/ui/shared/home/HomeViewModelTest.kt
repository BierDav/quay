package quay.ui.shared.home

import app.cash.turbine.test
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import quay.data.model.LocalizedText
import quay.data.model.TitleDetail
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.repository.LibraryRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `filters reactive library stream by movies and shows`() = runTest(dispatcher) {
        val repo = FakeLibraryRepository(
            listOf(
                TitleSummary(
                    id = TitleId("1"),
                    kind = TitleKind.MOVIE,
                    name = LocalizedText(en = "Arrival"),
                    originalTitle = "Arrival",
                    year = 2016,
                    poster = LocalizedText(),
                    backdrop = null,
                    logo = LocalizedText(),
                    availableCount = 1,
                    slotCount = 1,
                ),
                TitleSummary(
                    id = TitleId("2"),
                    kind = TitleKind.SHOW,
                    name = LocalizedText(en = "Severance"),
                    originalTitle = "Severance",
                    year = 2022,
                    poster = LocalizedText(),
                    backdrop = null,
                    logo = LocalizedText(),
                    availableCount = 9,
                    slotCount = 9,
                ),
            ),
        )

        val vm = HomeViewModel(repo)
        vm.uiState.test {
            // Skip initial loading state
            awaitItem()
            val all = awaitItem()
            assertEquals(2, all.titles.size)

            vm.selectFilter(LibraryFilter.MOVIES)
            val movies = awaitItem()
            assertEquals(listOf(TitleId("1")), movies.titles.map { it.id })

            vm.selectFilter(LibraryFilter.SHOWS)
            val shows = awaitItem()
            assertEquals(listOf(TitleId("2")), shows.titles.map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
    }

    private class FakeLibraryRepository(initial: List<TitleSummary>) : LibraryRepository {
        private val items = MutableStateFlow(initial)
        override fun watchLibrary(): Flow<List<TitleSummary>> = items
        override fun watchTitle(titleId: TitleId): Flow<TitleDetail?> = items.map { null }
    }
}
