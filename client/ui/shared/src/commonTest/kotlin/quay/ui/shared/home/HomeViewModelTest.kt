package quay.ui.shared.home

import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.PagingData
import androidx.paging.testing.asSnapshot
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
    fun `it has the whole library and the newest titles and follows both`() = runTest(dispatcher) {
        val library = FakeLibraryRepository((1..60).map(::title))
        val viewModel = HomeViewModel(library)

        assertEquals(library.titles.value, viewModel.titles.asSnapshot())
        viewModel.newest.test {
            assertEquals(emptyList(), awaitItem())
            assertEquals((1..50).map(::title), awaitItem())

            library.titles.value = listOf(title(61)) + library.titles.value
            assertEquals((listOf(61) + (1..49)).map(::title), awaitItem())
        }
        assertEquals(61, viewModel.titles.asSnapshot().size)
    }

    private fun title(number: Int) = TitleSummary(
        id = TitleId("$number"),
        kind = if (number % 2 == 0) TitleKind.MOVIE else TitleKind.SHOW,
        name = LocalizedText(en = "Title $number"),
        originalTitle = "Title $number",
        year = 2016,
        poster = LocalizedText(),
        backdrop = null,
        logo = LocalizedText(),
        availableCount = 1,
        slotCount = 1,
    )

    private class FakeLibraryRepository(initial: List<TitleSummary>) : LibraryRepository {
        val titles = MutableStateFlow(initial)
        private val loaded = LoadState.NotLoading(endOfPaginationReached = true).let { LoadStates(it, it, it) }
        override fun watchLibrary(): Flow<PagingData<TitleSummary>> = titles.map { PagingData.from(it, loaded) }
        override fun watchNewest(limit: Int): Flow<List<TitleSummary>> = titles.map { it.take(limit) }
        override fun watchTitle(titleId: TitleId): Flow<TitleDetail?> = titles.map { null }
    }
}
