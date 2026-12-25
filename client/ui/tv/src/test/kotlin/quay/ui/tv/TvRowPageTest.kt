package quay.ui.tv

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import quay.ui.shared.restore.PageItemKeys
import quay.ui.shared.restore.rememberPageListState
import kotlin.test.BeforeTest
import kotlin.test.Test

/** A page of rows on Android TV gives focus back to the card it was left from, also when rows load in above it. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [ROBOLECTRIC_SDK], application = Application::class, qualifiers = "w960dp-h540dp-land-television-xhdpi")
class TvRowPageTest {
    private val focus = TvFocusMemory(TOP)
    private var open by mutableStateOf(true)
    private var rows by mutableStateOf(ALL_ROWS)

    @BeforeTest
    fun registerTestActivity() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
    }

    @Test
    fun `focus returns to a card whose row loads later than the page`() = runComposeUiTest {
        showPages()
        leaveFrom("films:2")

        rows = listOf("trending", "series")
        comeBack()
        onNode(isFocused()).assertDoesNotExist()
        rows = ALL_ROWS
        waitForIdle()

        onNodeWithTag("films:2").assertIsFocused().assertIsDisplayed()
    }

    @Test
    fun `focus returns to a card whose row has moved down`() = runComposeUiTest {
        rows = listOf("trending", "films")
        showPages()
        leaveFrom("films:2")

        rows = ALL_ROWS
        comeBack()

        onNodeWithTag("films:2").assertIsFocused().assertIsDisplayed()
    }

    @Test
    fun `the page's main button takes focus off screen when the card is gone`() = runComposeUiTest {
        showPages()
        leaveFrom("films:2")

        rows = ALL_ROWS - "films"
        comeBack()
        onNode(isFocused()).assertDoesNotExist()
        // What the navigation does once it has waited long enough.
        focus.restoreKey = TOP
        waitForIdle()

        onNodeWithTag(TOP).assertIsFocused().assertIsDisplayed()
    }

    @Test
    fun `the page stays where the user went before the card was there`() = runComposeUiTest {
        showPages()
        leaveFrom("films:2")

        rows = listOf("trending")
        comeBack()
        onNodeWithTag("trending:0").requestFocus()
        rows = ALL_ROWS
        waitForIdle()

        onNodeWithTag("trending:0").assertIsFocused().assertIsDisplayed()
    }

    /** Shows the pages for a remote: in touch mode, which Robolectric starts in, cards don't take focus. */
    private fun ComposeUiTest.showPages() {
        lateinit var input: InputModeManager
        setContent {
            input = LocalInputModeManager.current
            Pages()
        }
        runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        waitForIdle()
    }

    private fun ComposeUiTest.leaveFrom(card: String) {
        onNodeWithTag(PAGE).performScrollToNode(hasTestTag(card))
        onNodeWithTag(card).requestFocus().assertIsFocused()
        open = false
        waitForIdle()
    }

    private fun ComposeUiTest.comeBack() {
        focus.restore(fallback = TOP)
        open = true
        waitForIdle()
    }

    /** The page of rows, or nothing while the user is on another page. */
    @Composable
    private fun Pages() {
        val pages = rememberSaveableStateHolder()
        if (open) pages.SaveableStateProvider("rows") { RowPage() }
    }

    @Composable
    private fun RowPage() {
        val keys = remember { PageItemKeys() }
        TvRowPage(focus, keys, rememberPageListState(keys), Modifier.testTag(PAGE)) {
            item(key = "top") {
                Box(Modifier.fillMaxWidth().height(400.dp)) { Card(TOP) }
            }
            rows.forEach { row ->
                item(key = row) {
                    TvShelf(title = null) {
                        items(count = 4) { Card("$row:$it") }
                    }
                }
            }
        }
    }

    @Composable
    private fun Card(key: String) {
        Box(Modifier.restorableFocus(focus, key).testTag(key).size(width = 120.dp, height = 180.dp).clickable {})
    }

    private companion object {
        const val PAGE = "page"
        const val TOP = "top:play"

        val ALL_ROWS = listOf("trending", "watchlist", "series", "documentaries", "films", "shorts")
    }
}

/** The newest Android SDK that Robolectric (see libs.versions.toml) runs; the app itself targets a newer one. */
private const val ROBOLECTRIC_SDK = 36
