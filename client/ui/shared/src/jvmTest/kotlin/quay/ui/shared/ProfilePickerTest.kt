package quay.ui.shared

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.Image
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import quay.data.model.ProfileId
import quay.data.repository.OfflineFirstLibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.i18n.InMemoryLanguageStore
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalLanguageSettings
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.screens.ADD_PROFILE_TAG
import quay.ui.shared.screens.CONFIRM_SIGN_OUT_TAG
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.ProfileGate
import quay.ui.shared.screens.SharedProfilePickerScreen
import quay.ui.shared.screens.SharedSettingsScreen
import quay.ui.shared.screens.SharedSignInScreen
import quay.ui.shared.screens.defaultTag
import quay.ui.shared.screens.profileTileTag
import quay.ui.shared.screens.signOutTag
import quay.ui.theme.QuayTheme
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Several profiles signed in on one device: the picker, switching from the account screen, and going back. */
@OptIn(ExperimentalTestApi::class, DelicateCoilApi::class)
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
        SingletonImageLoader.reset()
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
            SharedProfilePickerScreen(profiles, onPick = { picked += it }, onAdd = { added++ }, onSettings = {})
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
    fun `long names take two lines without an ellipsis, on a narrow phone with large text too`() {
        val profile = ProfileChoice("p-1", "David Emanuel Bieregger", "https://quay.test")
        for ((width, fontScale) in listOf(360 to 1f, 360 to 1.15f, 900 to 1f)) {
            render("profile-long-name", width, 700, waitFor = profile.name, content = {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                    SharedProfilePickerScreen(listOf(profile), onPick = {}, onAdd = {}, onSettings = {})
                }
            }) {
                val layouts = mutableListOf<TextLayoutResult>()
                onNodeWithText(profile.name, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                assertEquals(2, layouts.single().lineCount, "$width dp at $fontScale")
                assertFalse(layouts.single().hasVisualOverflow, "$width dp at $fontScale")
                // Two tiles share a row even on the narrow phone.
                assertEquals(
                    onNodeWithTag(profileTileTag(profile)).fetchSemanticsNode().positionInRoot.y,
                    onNodeWithTag(ADD_PROFILE_TAG).fetchSemanticsNode().positionInRoot.y,
                )
            }
        }
    }

    /** The initial, the photo's BlurHash and the photo take over from each other; a photo that fails gives way back. */
    @Test
    fun `a profile's photo fades in over its BlurHash, and one that can't load leaves the initial`() {
        val gate = CompletableDeferred<Boolean>()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(PlatformContext.INSTANCE).components {
                add(
                    Fetcher.Factory<Uri> { data, _, _ ->
                        Fetcher {
                            check(gate.await() && "ada" in data.toString()) { "no photo" }
                            ImageFetchResult(solid(Color.Red), false, DataSource.NETWORK)
                        }
                    },
                )
            }.build(),
        )
        // A BlurHash of one component: plain blue.
        val profiles = listOf("ada", "grace").map {
            ProfileChoice(it, it, "https://quay.test", "https://id.test/$it.png", "000036")
        }
        render("profile-photos", 900, 700, waitFor = "Who’s watching?", content = {
            SharedProfilePickerScreen(profiles, onPick = {}, onAdd = {}, onSettings = {})
        }) {
            fun face(index: Int): Color {
                val tile = onNodeWithTag(profileTileTag(profiles[index])).captureToImage()
                return tile.toPixelMap()[tile.width / 2, tile.width / 4]
            }
            waitUntil(timeoutMillis = 10_000) { face(0).blue > 0.95f && face(0).red < 0.05f && face(1).blue > 0.95f }
            mainClock.autoAdvance = false
            gate.complete(true)
            // Partway, the photo and its preview mix; nothing of the tile behind them shows through as they do.
            waitUntil(timeoutMillis = 10_000) {
                mainClock.advanceTimeByFrame()
                face(0).red in 0.2f..0.8f
            }
            val midway = face(0)
            assertEquals(1f, midway.red + midway.blue, 0.05f, "midway: $midway")
            assertTrue(midway.green < 0.05f, "midway: $midway")
            mainClock.autoAdvance = true
            waitUntil(timeoutMillis = 10_000) { face(0).red > 0.95f && face(1).blue < 0.95f }
            assertTrue(face(0).blue < 0.05f)
        }
    }

    private class Actions : ProfileActions {
        val calls = mutableListOf<String>()

        override fun pick(profile: ProfileChoice) {
            calls += "pick ${profile.name}"
        }

        override fun add() {
            calls += "add"
        }

        override fun setDefault(profile: ProfileChoice?) {
            calls += "default ${profile?.name}"
        }

        override fun signOut(profile: ProfileChoice) {
            calls += "sign out ${profile.name}"
        }
    }

    private val ada = ProfileChoice("p-1", "Ada", "https://quay.test")
    private val grace = ProfileChoice("p-2", "Grace", "https://quay.test")

    @Test
    fun `Account asks who's watching, and its settings button opens the settings`() {
        val actions = Actions()
        val session = session.copy(profiles = DeviceProfiles(listOf(ada, grace), actions))
        // Without motion: Home's backdrop drift and carousel would play frame after frame before the page counts as
        // idle, which took CI's CPU renderer past the test's time limit.
        render("account-picker", 1200, 900, waitFor = "Account", motion = TestMotion(), content = {
            QuayApp(viewModel { HomeViewModel(session.library) }, session, platform, applyTheme = false)
        }) {
            onNodeWithText("Account", useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 15_000) {
                onAllNodesWithTag(profileTileTag(ada)).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag(profileTileTag(ada)).assertIsSelected()
            onNodeWithTag(profileTileTag(grace)).performClick()
            onNodeWithContentDescription("Settings").performClick()
            waitUntil(timeoutMillis = 15_000) { onAllNodesWithText("This device").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithContentDescription("Back").performClick()
            waitUntil(timeoutMillis = 15_000) { onAllNodesWithText("This device").fetchSemanticsNodes().isEmpty() }
            // The open one is only gone back to.
            onNodeWithTag(profileTileTag(ada)).performClick()
            waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag(profileTileTag(ada)).fetchSemanticsNodes().isEmpty() }
        }
        assertEquals(listOf("pick Grace"), actions.calls)
    }

    @Test
    fun `the settings sign out the profile chosen, once confirmed, and add another`() {
        val actions = Actions()
        val profiles = DeviceProfiles(listOf(ada, grace), actions)
        render("settings", 412, 2200, waitFor = "Settings", content = {
            SharedSettingsScreen(profiles, onBack = {
            }, session = session.copy(profiles = profiles), platform = platform)
        }) {
            onNodeWithTag(signOutTag(grace)).performClick()
            onNodeWithText("Cancel").performClick()
            onNodeWithTag(signOutTag(grace)).performClick()
            expect("Sign out Grace?")
            onNodeWithTag(CONFIRM_SIGN_OUT_TAG).performClick()
            onNodeWithText("Add profile").performClick()
            waitForIdle()
        }
        assertEquals(listOf("sign out Grace", "add"), actions.calls)
    }

    @Test
    fun `the star picks who opens at startup, and marks them in the picker`() {
        val actions = Actions()
        val starred = grace.copy(default = true)
        for (choices in listOf(listOf(ada, grace), listOf(ada, starred))) {
            render("default-profile", 412, 1400, waitFor = "Who’s watching?", content = {
                ProfileGate(DeviceProfiles(choices, actions), error = null)
            }) {
                val stars = onAllNodesWithContentDescription("Opens at startup", useUnmergedTree = true)
                stars.assertCountEquals(choices.count { it.default })
                onNodeWithContentDescription("Settings").performClick()
                waitForIdle()
                onNodeWithTag(defaultTag(grace)).performClick()
                waitForIdle()
            }
        }
        assertEquals(listOf("default Grace", "default null"), actions.calls)
    }

    @Test
    fun `while nobody is watching yet, the picker's settings manage the profiles alone`() {
        render("gate", 412, 1400, waitFor = "Who’s watching?", content = {
            // As a phone has it: the language is the device's own to set, whoever is watching.
            CompositionLocalProvider(LocalLanguageSettings provides LanguageSettings(InMemoryLanguageStore())) {
                ProfileGate(DeviceProfiles(listOf(ada, grace), Actions()), error = null)
            }
        }) {
            onNodeWithContentDescription("Settings").performClick()
            waitForIdle()
            expect("Profiles", "Ada", "Grace", "This device", "Language")
            assertTrue(onAllNodesWithText("SerienStream (s.to)").fetchSemanticsNodes().isEmpty())
            onNodeWithContentDescription("Back").performClick()
            waitForIdle()
            expect("Who’s watching?")
        }
    }

    @Test
    fun `signing in another profile can go back`() {
        var back = 0
        render("sign-in-another", 412, 900, waitFor = "Back to profiles", content = {
            SharedSignInScreen("https://quay.test", error = null, onSignIn = {}, onBack = { back++ })
        }) {
            onNodeWithText("Back to profiles").performClick()
            waitForIdle()
        }
        assertEquals(1, back)
    }

    private fun render(
        name: String,
        width: Int,
        height: Int,
        waitFor: String,
        motion: CoroutineContext = EmptyCoroutineContext,
        content: @Composable () -> Unit,
        checks: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width, height, effectContext = motion) {
        setContent { QuayTheme { Surface(content = content) } }
        waitUntil(timeoutMillis = 15_000) {
            onAllNodesWithText(waitFor, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        checks()
    }

    private fun solid(color: Color): Image {
        val bitmap = Bitmap()
        bitmap.allocN32Pixels(8, 8)
        bitmap.erase(color.toArgb())
        bitmap.setImmutable()
        return bitmap.asImage()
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
