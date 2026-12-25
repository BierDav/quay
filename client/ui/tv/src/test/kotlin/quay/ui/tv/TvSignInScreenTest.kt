package quay.ui.tv

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextRange
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The server's address is typed with a remote: no tap ever puts the cursor behind the "https://" it starts with. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [ROBOLECTRIC_SDK], application = Application::class, qualifiers = "w960dp-h540dp-land-television-xhdpi")
class TvSignInScreenTest {
    private val used = mutableListOf<String>()
    private val signIn = object : TvSignIn {
        override fun start(server: String) = Unit

        override fun useServer(server: String) {
            used += server
        }
    }

    @BeforeTest
    fun registerTestActivity() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
    }

    @Test
    fun `typing goes behind https`() = runComposeUiTest {
        setContent { TvSignInScreen(server = "", error = null, signIn = signIn) }

        // One letter at a time, as the TV's keyboard sends them.
        "quay.example".forEach { address().performTextInput(it.toString()) }
        address().assertTextEquals("https://quay.example")
        address().performImeAction()

        assertEquals(listOf("https://quay.example"), used)
    }

    @Test
    fun `typing goes behind the server in use`() = runComposeUiTest {
        setContent { TvSignInScreen(server = "https://quay.example", error = null, signIn = signIn) }

        address().performTextInput(":8443")

        address().assertTextEquals("https://quay.example:8443")
    }

    @Test
    fun `typing stays where the cursor was moved to`() = runComposeUiTest {
        setContent { TvSignInScreen(server = "https://quay.example", error = null, signIn = signIn) }

        address().performTextInputSelection(TextRange("https://".length))
        "tv.".forEach { address().performTextInput(it.toString()) }

        address().assertTextEquals("https://tv.quay.example")
    }

    private fun ComposeUiTest.address() = onNode(hasSetTextAction())
}

/** The newest Android SDK that Robolectric (see libs.versions.toml) runs; the app itself targets a newer one. */
private const val ROBOLECTRIC_SDK = 36
