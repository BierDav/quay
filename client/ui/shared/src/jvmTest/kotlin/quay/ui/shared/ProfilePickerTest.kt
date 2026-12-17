package quay.ui.shared

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import quay.data.model.ProfileId
import quay.data.repository.OfflineFirstLibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.screens.ADD_PROFILE_TAG
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.SharedAccountScreen
import quay.ui.shared.screens.SharedProfilePickerScreen
import quay.ui.shared.screens.SharedSignInScreen
import quay.ui.shared.screens.profileTileTag
import quay.ui.theme.QuayTheme
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Several profiles signed in on one device: the picker, switching from the account screen, and going back. */
@OptIn(ExperimentalTestApi::class)
class ProfilePickerTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private lateinit var platform: FakePlatform

    @BeforeTest
    fun setUp() = runBlocking<Unit> {
        dbDir = Files.createTempDirectory("quay-profiles-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId("p-1"),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
        platform = FakePlatform(mockApi())
    }

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
    }

    private val session get() = QuaySession(
        "Ada",
        "https://quay.test",
        store,
        OfflineFirstLibraryRepository(store.session.database),
    )

    @Test
    fun `with several profiles signed in, whoever starts picks theirs or adds one`() {
        val profiles = listOf(
            ProfileChoice("p-1", "Ada", "https://quay.test"),
            ProfileChoice("p-2", "Grace", "https://quay.test"),
        )
        val picked = mutableListOf<ProfileChoice>()
        var added = 0
        render("profile-picker", 900, 700, waitFor = "Who’s watching?", content = {
            SharedProfilePickerScreen(profiles, onPick = { picked += it }, onAdd = { added++ })
        }) {
            expect("Who’s watching?", "Ada", "Grace", "Add profile")
            onNodeWithTag(profileTileTag(profiles[1])).performClick()
            onNodeWithTag(ADD_PROFILE_TAG).performClick()
            waitForIdle()
        }
        assertEquals(listOf(profiles[1]), picked)
        assertEquals(1, added)
    }

    @Test
    fun `the account screen switches profile, and signing in another one can go back`() {
        var switched = 0
        var back = 0
        render("account-switch", 412, 1400, waitFor = "Switch profile", content = {
            SharedAccountScreen(session.copy(onSwitchProfile = { switched++ }), platform, onSignOut = {})
        }) {
            onNodeWithText("Switch profile").performClick()
            waitForIdle()
        }
        render("sign-in-another", 412, 900, waitFor = "Back to profiles", content = {
            SharedSignInScreen("https://quay.test", error = null, onSignIn = {}, onBack = { back++ })
        }) {
            onNodeWithText("Back to profiles").performClick()
            waitForIdle()
        }
        assertEquals(1, switched)
        assertEquals(1, back)
        // Without anywhere to switch to, neither shows.
        render("account-single", 412, 1400, waitFor = "Sign out", content = {
            SharedAccountScreen(session, platform, onSignOut = {})
        }) {
            assertTrue(onAllNodesWithText("Switch profile").fetchSemanticsNodes().isEmpty())
        }
    }

    private fun render(
        name: String,
        width: Int,
        height: Int,
        waitFor: String,
        content: @Composable () -> Unit,
        checks: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width, height) {
        setContent { QuayTheme { Surface(content = content) } }
        waitUntil(timeoutMillis = 15_000) {
            onAllNodesWithText(waitFor, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        checks()
    }

    private fun ComposeUiTest.expect(vararg texts: String) {
        for (text in texts) {
            assertTrue(
                onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(),
                "expected \"$text\"",
            )
        }
    }
}
