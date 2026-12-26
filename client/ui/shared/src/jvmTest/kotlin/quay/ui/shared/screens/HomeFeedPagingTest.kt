package quay.ui.shared.screens

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.HomeRowDTO
import quay.ui.shared.FakePlatform
import quay.ui.shared.mockApi
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import quay.ui.shared.tv.tvSnapScroll
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class HomeFeedPagingTest {
    @Test
    fun `Down continues into the next page without having to focus its loading message`() =
        runDesktopComposeUiTest(width = 480, height = 180) {
            val platform = FakePlatform(mockApi())
            val film = CatalogItemDTO(CatalogItemDTO.Kind.MOVIE, "Test", "Test", "", 1, 7.0)
            val pages = HomePages().apply {
                nextPage.longValue = 1
                rows.value = listOf("First", "Last").map { HomeRowDTO(listOf(film), it, HomeRowDTO.Style.POSTER, it) }
            }
            setContent {
                TvRemoteScope(TvRemote(), onExit = {}) {
                    val list = rememberLazyListState()
                    val feed = rememberHomeFeedState(
                        list,
                        emptyList(),
                        platform,
                        "en",
                        "en-US",
                        DislikedTitles(emptySet(), emptySet()),
                        pages,
                    )
                    LazyColumn(Modifier.tvSnapScroll(list, Orientation.Vertical), state = list) {
                        items(feed.rows, key = ::feedRowKey) {
                            Button({}, Modifier.height(180.dp)) { Text(it.title) }
                        }
                        feed.nextPage?.let { item(key = feedPageKey(it)) { Text("Loading…") } }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("First").assertIsFocused()
            assertEquals(2, pages.rows.value.size)
            onRoot().performKeyInput { pressKey(Key.DirectionDown) }
            waitUntil(timeoutMillis = 5_000) { pages.rows.value.size > 2 }
            onRoot().performKeyInput { pressKey(Key.DirectionDown) }
            onNodeWithText("Top 10 series today").assertIsFocused()
        }
}
