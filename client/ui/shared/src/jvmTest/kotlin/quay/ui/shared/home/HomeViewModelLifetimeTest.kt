package quay.ui.shared.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.paging.PagingData
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import quay.data.model.TitleId
import quay.data.model.TitleSummary
import quay.data.repository.LibraryRepository
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class HomeViewModelLifetimeTest {
    @Test
    fun `leaving the signed-in app and coming back leaves no old library collecting`() {
        val collecting = AtomicInteger()
        val library = object : LibraryRepository {
            override fun watchLibrary() = flow<PagingData<TitleSummary>> {
                collecting.incrementAndGet()
                try {
                    awaitCancellation()
                } finally {
                    collecting.decrementAndGet()
                }
            }

            override fun watchNewest(limit: Int) = flowOf(emptyList<TitleSummary>())
            override fun watchTitle(titleId: TitleId) = flowOf(null)
        }
        var signedIn by mutableStateOf(true)
        runDesktopComposeUiTest(100, 100) {
            setContent { if (signedIn) rememberHomeLibrary(homeViewModel(library)) }
            repeat(3) {
                waitForIdle()
                signedIn = false
                waitForIdle()
                signedIn = true
            }
            waitForIdle()
            assertEquals(1, collecting.get())
        }
    }
}
