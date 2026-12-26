package quay.ui.tv

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import quay.api.generated.models.TitlePreferenceOutputBody
import quay.api.generated.models.TitleRatingsOutputBody
import quay.data.model.EpisodeId
import quay.data.model.LocalizedText
import quay.data.model.MediaQuality
import quay.data.model.ShowEpisode
import quay.data.model.TitleId
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.restore.PageItemKeys
import quay.ui.shared.restore.rememberPageListState
import quay.ui.shared.screens.LocalTitlePreferenceScope
import quay.ui.shared.screens.TitlePreference
import quay.ui.shared.screens.TitleScreenData
import quay.ui.shared.screens.rememberTitlePreferenceState
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The buttons of a title's page on Android TV, driven by the remote's keys. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [ROBOLECTRIC_SDK], application = Application::class, qualifiers = TV_SCREEN)
class TvTitleButtonsTest {
    private val focus = TvFocusMemory(TITLE_INITIAL_FOCUS)
    private var open by mutableStateOf(true)
    private var action by mutableStateOf(TitleAction("Play", progress = null, play = {}))
    private var saves = 0

    /** How many seasons the series has, or none for the plain row of cards most tests need. */
    private var seasons = 0
    private var openSeason = 1

    private var delayFirst = false
    private lateinit var pending: Continuation<*>

    /** The tests press Like and then Dislike. Optionally hold the first response until after Back. */
    private val platform = Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(QuayPlatformBridge::class.java),
    ) { _, method, arguments ->
        if (method.name != "withApi") return@newProxyInstance null
        saves++
        if (delayFirst && saves == 1) {
            pending = arguments.last() as Continuation<*>
            COROUTINE_SUSPENDED
        } else {
            TitlePreferenceOutputBody(
                "harbour",
                watched = false,
                watchlisted = false,
                rating = if (saves ==
                    1
                ) {
                    1
                } else {
                    -1
                },
            )
        }
    } as QuayPlatformBridge

    @BeforeTest
    fun setUp() = registerTestActivity()

    @Test
    fun `the buttons follow Play to the right`() = runComposeUiTest {
        showForRemote { Page() }

        focused().assertTextEquals("Play")
        BUTTONS.drop(1).forEach { label ->
            press(Key.DirectionRight)
            focused().assertTextEquals(label).assertIsDisplayed()
        }
        press(Key.DirectionRight)
        focused().assertTextEquals(BUTTONS.last())
    }

    @Test
    fun `Down leads from every button to the episodes, and Up back to it`() = runComposeUiTest {
        showForRemote { Page() }

        BUTTONS.forEachIndexed { index, label ->
            if (index > 0) press(Key.DirectionRight)
            press(Key.DirectionDown)
            onNodeWithTag("episode:0").assertIsFocused().assertIsDisplayed()
            press(Key.DirectionUp)
            focused().assertTextEquals(label).assertIsDisplayed()
        }
    }

    @Test
    fun `a row too long for the screen scrolls to the focused button`() = runComposeUiTest {
        action = TitleAction("Converting the film for this TV, about 12 minutes left", progress = 0.4f, play = null)
        showForRemote { Page() }

        repeat(BUTTONS.size - 1) { press(Key.DirectionRight) }
        focused().assertTextEquals(BUTTONS.last()).assertIsDisplayed()
        repeat(BUTTONS.size - 1) { press(Key.DirectionLeft) }
        focused().assertTextEquals(action.label).assertIsDisplayed()
    }

    @Test
    fun `OK sets a preference at once and keeps the focus`() = runComposeUiTest {
        showForRemote { Page() }

        repeat(BUTTONS.indexOf("Like")) { press(Key.DirectionRight) }
        press(Key.Enter)
        focused().assertTextEquals("Liked")
        press(Key.DirectionRight)
        press(Key.Enter)
        focused().assertTextEquals("Disliked")
        onNodeWithText("Like").assertExists()
        assertEquals(2, saves)
    }

    @Test
    fun `Back while Like is pending still sends the later Dislike`() = runComposeUiTest {
        delayFirst = true
        showForRemote { Page() }
        repeat(BUTTONS.indexOf("Like")) { press(Key.DirectionRight) }
        press(Key.Enter)
        press(Key.DirectionRight)
        press(Key.Enter)
        focused().assertTextEquals("Disliked")
        assertEquals(1, saves)

        open = false
        waitForIdle()
        pending.resumeWithException(IllegalStateException("First save failed"))
        waitForIdle()
        assertEquals(2, saves)
    }

    @Test
    fun `coming back to the page returns to the button it was left from`() = runComposeUiTest {
        showForRemote { Page() }
        repeat(BUTTONS.indexOf("Watchlist")) { press(Key.DirectionRight) }

        open = false
        waitForIdle()
        focus.restore(fallback = TITLE_INITIAL_FOCUS)
        open = true
        waitForIdle()

        focused().assertTextEquals("Watchlist").assertIsDisplayed()
    }

    @Test
    fun `Down leads to the open season, not to the one below the button`() = runComposeUiTest {
        seasons = 4
        showForRemote { Page() }

        repeat(BUTTONS.size - 1) { press(Key.DirectionRight) }
        press(Key.DirectionDown)

        focused().assertTextEquals("Season 1")
    }

    @Test
    fun `Down leads to an open season far along the row`() = runComposeUiTest {
        seasons = 20
        openSeason = 15
        showForRemote { Page() }

        press(Key.DirectionDown)

        focused().assertTextEquals("Season 15").assertIsDisplayed()
    }

    private fun ComposeUiTest.focused(): SemanticsNodeInteraction = onNode(isFocused())

    private fun ComposeUiTest.press(key: Key) {
        onNode(isRoot()).performKeyInput { pressKey(key) }
        waitForIdle()
    }

    /** The title's page, or nothing while the user is on another one. */
    @Composable
    private fun Page() {
        val pages = rememberSaveableStateHolder()
        CompositionLocalProvider(LocalTitlePreferenceScope provides rememberCoroutineScope()) {
            if (open) pages.SaveableStateProvider("title") { TitlePage() }
        }
    }

    @Composable
    private fun TitlePage() {
        val keys = remember { PageItemKeys() }
        val preference = rememberTitlePreferenceState("harbour", synced = TitlePreference(), platform)
        TvRowPage(focus, keys, rememberPageListState(keys)) {
            item(key = TITLE_INITIAL_FOCUS) {
                TvTitleHeader(
                    name = "Harbour",
                    logoPath = null,
                    metadata = listOf("2026", "Drama"),
                    ratings = TitleRatingsOutputBody(rottenTomatoes = 83, ageRating = "16", minimumAge = 16),
                    quality = MediaQuality(),
                    overview = "A town by the sea.",
                    action = action,
                    onOpenTrailer = {},
                    preference = preference,
                    focus = focus,
                )
            }
            item(key = "episodes") {
                if (seasons == 0) {
                    TvShelf(title = "Season 1") { items(count = 6) { TestCard("episode:$it", focus) } }
                } else {
                    Seasons()
                }
            }
        }
    }

    @Composable
    private fun Seasons() {
        val episodes = (1..seasons).map(::episode)
        TvSeasonEpisodes(
            titleId = "harbour",
            data = TitleScreenData(null, emptyList(), episodes, emptyList(), null),
            nextEpisode = episode(openSeason),
            episodeProgress = emptyMap(),
            language = "en",
            focus = focus,
            play = { _, _, _ -> },
        )
    }

    private fun episode(season: Int) = ShowEpisode(
        id = EpisodeId("s$season"),
        titleId = TitleId("harbour"),
        seasonNumber = season,
        episodeNumber = 1,
        name = LocalizedText(en = "Tide $season"),
        still = null,
        airDate = null,
        runtimeMinutes = 45,
        videoId = null,
        live = false,
    )

    private companion object {
        val BUTTONS = listOf("Play", "Trailer", "Watchlist", "Like", "Dislike", "Mark as watched")
    }
}
