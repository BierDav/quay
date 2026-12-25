package quay.ui.shared

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.Surface
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import coil3.SingletonImageLoader
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.data.model.ProfileId
import quay.data.repository.OfflineFirstLibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.screens.TITLE_HERO_TAG
import quay.ui.shared.screens.TITLE_WATCH_TAG
import quay.ui.shared.tv.TV_WIDTH_DP
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import quay.ui.theme.QuayTheme
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The pages at the size a TV shows them at, a pixel for each dp: their layout, and the ring on a title's button. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class TvSizeTest : TvAppTest() {
    @Test
    fun `Home and a title's page have their desktop layouts on a TV`() = tvTest(TV_WIDTH_DP.toInt()) {
        // Only the wide hero has arrows beside its dots.
        assertEquals(
            1,
            onAllNodesWithContentDescription("Next featured title").fetchSemanticsNodes().size,
            "Home is wide",
        )
        openTitle()
        val hero = onNodeWithTag(TITLE_HERO_TAG).fetchSemanticsNode().boundsInRoot
        val watch = watchBounds()
        assertTrue(watch.bottom <= hero.bottom, "a wide page has the button on the artwork: $watch in $hero")
        assertTrue(watch.right < hero.center.x + watch.width / 2, "and at its start: $watch in $hero")
        assertRingAroundWatch("tv-size-title")
    }

    @Test
    fun `the ring around a title's button is whole where that is at the bottom of the screen`() = tvTest(960) {
        openTitle()
        assertRingAroundWatch("tv-size-title-narrow")
    }

    @Test
    fun `Down from a row's first card goes to the next row's name, and from there to its first card`() =
        tvTest(TV_WIDTH_DP.toInt()) {
            press(Key.DirectionDown)
            val card = checkNotNull(focusedBounds())
            press(Key.DirectionDown)
            assertEquals("Your watchlist", focusedLabel())
            press(Key.DirectionRight)
            assertEquals("Your watchlist", focusedLabel(), "beside the name is nothing to go to")
            press(Key.DirectionDown)
            // The name starts where the cards do, so the place alone doesn't tell them apart.
            assertEquals("Test Movie, 2023", focusedLabel())
            assertEquals(card.left, focusedBounds()?.left, "the first card, below the one before")
            press(Key.DirectionLeft)
            assertTrue(focusedLabel() in Rail, "Left leads to the rail, not to ${focusedLabel()} above")
        }

    private fun ComposeUiTest.assertRingAroundWatch(name: String) {
        runCatching { waitUntil(timeoutMillis = TIMEOUT_MS) { gaps(watchBounds()) == EvenGaps } }
        File(screenshots, "$name.png").writeBytes(
            requireNotNull(
                Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG),
            ).bytes,
        )
        assertEquals(EvenGaps, gaps(watchBounds()), "gaps left, above, right and below ${watchBounds()}")
    }

    /** How far the ring's line starts from [item] on the left, above, on the right and below; null where none is. */
    private fun ComposeUiTest.gaps(item: Rect): List<Int?> {
        val pixels = onRoot().captureToImage().toPixelMap()
        val middle = item.center
        return listOf<(Int) -> Boolean>(
            { pixels.bright(item.left - 1 - it, middle.y) },
            { pixels.bright(middle.x, item.top - 1 - it) },
            { pixels.bright(item.right + it, middle.y) },
            { pixels.bright(middle.x, item.bottom + it) },
        ).map { bright -> (0..SEARCH).firstOrNull(bright) }
    }

    private fun PixelMap.bright(x: Float, y: Float): Boolean =
        x.toInt() in 0 until width && y.toInt() in 0 until height &&
            this[x.toInt(), y.toInt()].luminance() > 0.8f

    private companion object {
        const val SEARCH = 12
        val EvenGaps = List<Int?>(4) { 4 }
    }
}
