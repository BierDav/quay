package quay.ui.shared.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalTestApi::class)
class RailArtworkSyncTest {
    @Test
    fun `rail geometry follows a scrolled hero in the same frame`() = runDesktopComposeUiTest(800, 600) {
        var published: RailArtwork? = null
        val listState = LazyListState()
        setContent {
            CompositionLocalProvider(LocalRailArtwork provides { published = it }) {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    item {
                        Box(
                            Modifier.fillMaxWidth().height(400.dp)
                                .railArtwork("https://img.test/a.jpg", HeroScrim.WIDE),
                        )
                    }
                    items(20) { Box(Modifier.fillMaxWidth().height(100.dp)) }
                }
            }
        }
        waitForIdle()
        val artwork = assertNotNull(published)
        assertEquals(0f, artwork.geometry.top)

        mainClock.autoAdvance = false
        runOnUiThread { listState.dispatchRawDelta(150f) }
        mainClock.advanceTimeByFrame()

        // Same artwork instance (no republish through composition), already at the hero's new position.
        assertEquals(artwork, published)
        assertEquals(-150f, artwork.geometry.top)
    }
}
