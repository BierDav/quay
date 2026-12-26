package quay.ui.tv

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.unit.dp
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** The newest Android SDK that Robolectric (see libs.versions.toml) runs; the app itself targets a newer one. */
internal const val ROBOLECTRIC_SDK = 36

/** A TV's screen, as Quay sees it. */
internal const val TV_SCREEN = "w960dp-h540dp-land-television-xhdpi"

/** Lets the tests open the activity they show their content in, which no manifest here names. */
internal fun registerTestActivity() {
    val app = RuntimeEnvironment.getApplication()
    shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
}

/** Shows [content] for a remote: in touch mode, which Robolectric starts in, cards don't take focus. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.showForRemote(content: @Composable () -> Unit) {
    lateinit var input: InputModeManager
    setContent {
        input = LocalInputModeManager.current
        content()
    }
    runOnIdle { input.requestInputMode(InputMode.Keyboard) }
    waitForIdle()
}

/** A card in a row, with [key] as its test tag. */
@Composable
internal fun TestCard(key: String, focus: TvFocusMemory) {
    Box(Modifier.restorableFocus(focus, key).testTag(key).size(width = 120.dp, height = 180.dp).clickable {})
}
