package quay.ui.tv

import android.app.Application
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import quay.api.generated.models.HeroItemDTO
import quay.ui.shared.screens.ProfileChoice
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [ROBOLECTRIC_SDK], application = Application::class, qualifiers = TV_SCREEN)
class TvHomeNavigationTest {
    @BeforeTest
    fun setUp() = registerTestActivity()

    @Test
    fun `every card up to the last and back sits where the first one was`() = runComposeUiTest {
        val focus = TvFocusMemory(null)
        showForRemote {
            TvShelf("Films") { items(10) { TestCard("film:$it", focus) } }
        }
        onNodeWithTag("film:0").requestFocus()
        val left = cardLeft(0)
        for (index in 1..9) {
            press(Key.DirectionRight)
            assertEquals(left, cardLeft(index), "Right to $index")
        }
        press(Key.DirectionRight)
        assertEquals(left, cardLeft(9))
        for (index in 8 downTo 0) {
            press(Key.DirectionLeft)
            assertEquals(left, cardLeft(index), "Left to $index")
        }
    }

    @Test
    fun `the picker starts on the open profile and scrolls the next one to the same position`() = runComposeUiTest {
        val profiles = (1..9).map { ProfileChoice("$it", "Profile $it", "https://quay.test") }
        val focus = TvFocusMemory(null)
        showForRemote {
            TvProfilePicker(
                profiles,
                null,
                {},
                {},
                {},
                focus = focus,
                open = profiles[7],
            )
        }
        focus.restoreKey = TV_CONTENT_FOCUS
        waitForIdle()
        val left = onNodeWithContentDescription("Profile 8").assertIsFocused().fetchSemanticsNode().positionInRoot.x
        press(Key.DirectionRight)
        val next = onNodeWithContentDescription("Profile 9").assertIsFocused().fetchSemanticsNode().positionInRoot.x
        assertEquals(left, next)
        repeat(8) { press(Key.DirectionLeft) }
        onNodeWithContentDescription("Profile 1").assertIsFocused()
        focus.restoreKey = TV_CONTENT_FOCUS
        waitForIdle()
        onNodeWithContentDescription("Profile 8").assertIsFocused()
    }

    @Test
    fun `the anchor follows the reading direction`() = runComposeUiTest {
        val focus = TvFocusMemory(null)
        showForRemote {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TvShelf("Films") { items(3) { TestCard("film:$it", focus) } }
            }
        }
        onNodeWithTag("film:0").requestFocus()
        val start = cardLeft(0)
        press(Key.DirectionLeft)
        assertEquals(start, cardLeft(1))
    }

    @Test
    fun `the hero stops at the last film and Left from the first reaches the sidebar`() = runComposeUiTest {
        val focus = TvFocusMemory(HOME_INITIAL_FOCUS)
        val films = (1..2).map {
            HeroItemDTO(emptyList(), HeroItemDTO.Kind.MOVIE, "Film $it", "Film $it", "", 0.0, it, 7.0)
        }
        var opened = 0
        showForRemote {
            Row {
                TestCard("sidebar", focus)
                TvHeroCarousel(films, focus, true, { opened = it.tmdbId }, { null }, {})
            }
        }
        press(Key.DirectionRight)
        press(Key.DirectionRight)
        press(Key.Enter)
        assertEquals(2, opened)
        press(Key.DirectionLeft)
        press(Key.Enter)
        assertEquals(1, opened)
        press(Key.DirectionLeft)
        onNodeWithTag("sidebar").assertIsFocused()
    }

    private fun ComposeUiTest.cardLeft(index: Int) =
        onNodeWithTag("film:$index").assertIsFocused().fetchSemanticsNode().positionInRoot.x

    private fun ComposeUiTest.press(key: Key) {
        onNode(isRoot()).performKeyInput { pressKey(key) }
        waitForIdle()
    }
}
