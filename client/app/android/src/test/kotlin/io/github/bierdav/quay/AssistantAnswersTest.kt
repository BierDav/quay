package io.github.bierdav.quay

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import androidx.appfunctions.AppFunctionNotSupportedException
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import quay.api.generated.models.ConnectDevice
import quay.data.model.LocalizedText
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.player.PlaybackPhase
import quay.player.PlaybackStatus
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.assistant.TitleChoice
import quay.ui.shared.connect.WatchPlace
import quay.ui.shared.connect.WatchPlaceKind
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

/** What assistants are told, in results and in errors. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [ROBOLECTRIC_SDK], application = Application::class)
class AssistantAnswersTest {
    private val homeAlone = title("kevin", "Kevin – Allein zu Haus", "Home Alone", 1990)
    private val grinch = title("grinch-2000", "Der Grinch", "How the Grinch Stole Christmas", 2000)
    private val animated = title("grinch-2018", "Der Grinch", "The Grinch", 2018, available = 0)
    private val show = title("show", "Dark", "Dark", 2017, TitleKind.SHOW, available = 26)

    private fun title(
        id: String,
        german: String,
        english: String,
        year: Int,
        kind: TitleKind = TitleKind.MOVIE,
        available: Int = 1,
    ) = TitleSummary(
        id = TitleId(id),
        kind = kind,
        name = LocalizedText(de = german, en = english),
        originalTitle = english,
        year = year,
        poster = LocalizedText(),
        backdrop = null,
        logo = LocalizedText(),
        availableCount = available,
        slotCount = 26,
    )

    private fun place(name: String, reachable: Boolean = true, kind: WatchPlaceKind = WatchPlaceKind.TV) = WatchPlace(
        id = "id-$name",
        name = name,
        kind = kind,
        through = "Mac mini".takeIf { kind == WatchPlaceKind.AIRPLAY },
        device = ConnectDevice(
            active = false,
            canPlay = true,
            connectedAt = Instant.DISTANT_PAST,
            id = "id-$name",
            kind = ConnectDevice.Kind.TV,
            name = name,
            updatedAt = Instant.DISTANT_PAST,
        ).takeIf { reachable },
    )

    private fun <T : AppFunctionException> assertError(
        type: KClass<T>,
        error: AssistantError,
        vararg says: String,
        ask: () -> Unit,
    ) {
        val message = assertFailsWith(type) { ask() }.errorMessage.orEmpty()
        assertTrue(message.startsWith("${error.name}: "), message)
        for (words in says) assertTrue(words in message, "\"$words\" is not in: $message")
    }

    @Test
    fun `a title is told by its name in the owner's language, its other names and its year`() {
        val german = homeAlone.asLibraryTitle("de")
        assertEquals("Kevin – Allein zu Haus", german.name)
        assertEquals(listOf("Home Alone"), german.otherNames)
        assertEquals(1990, german.year)
        assertEquals(KIND_FILM, german.kind)
        assertTrue(german.playable)
        assertNull(german.playableEpisodes)

        assertEquals("Home Alone", homeAlone.asLibraryTitle("en").name)
        assertEquals(false, animated.asLibraryTitle("en").playable)
        assertEquals(26, show.asLibraryTitle("en").playableEpisodes)
        assertEquals(KIND_SERIES, show.asLibraryTitle("en").kind)
    }

    @Test
    fun `a choice is passed on, and anything else says what to do about it`() {
        val ready = TitleChoice.Ready(homeAlone, null, PlaybackRequest("kevin", null, "v", "Home Alone", null))
        assertSame(ready, ready.orThrow("home alone"))

        assertError(AppFunctionElementNotFoundException::class, AssistantError.TITLE_NOT_FOUND, "Die Hard") {
            TitleChoice.NoSuchTitle.orThrow("Die Hard")
        }
        assertError(
            AppFunctionInvalidArgumentException::class,
            AssistantError.SEVERAL_TITLES,
            "(2000), titleId grinch-2000",
            "(2018), titleId grinch-2018",
        ) { TitleChoice.SeveralTitles(listOf(grinch, animated)).orThrow("Der Grinch") }
        assertError(AppFunctionNotSupportedException::class, AssistantError.NOT_PLAYABLE, "Der Grinch", "(2018)") {
            TitleChoice.NotAvailable(animated).orThrow("grinch-2018")
        }
        assertError(AppFunctionElementNotFoundException::class, AssistantError.EPISODE_NOT_FOUND, "seasons 1, 2, 3") {
            TitleChoice.NoSuchEpisode(show, listOf(1, 2, 3)).orThrow("Dark")
        }
        assertError(AppFunctionInvalidArgumentException::class, AssistantError.SEASON_NEEDED, "seasons 1, 2, 3") {
            TitleChoice.SeasonNeeded(show, listOf(1, 2, 3)).orThrow("Dark")
        }
        assertError(AppFunctionInvalidArgumentException::class, AssistantError.NOT_A_SERIES, "Home Alone") {
            TitleChoice.NotAShow(homeAlone).orThrow("Home Alone")
        }
    }

    @Test
    fun `a device that isn't there or could be several is asked about, never guessed`() {
        val places = listOf(place("Bedroom TV"), place("Wohnzimmer", kind = WatchPlaceKind.AIRPLAY))

        assertEquals("Bedroom TV", places.oneCalled("the bedroom").name)
        assertError(
            AppFunctionElementNotFoundException::class,
            AssistantError.DEVICE_NOT_FOUND,
            "Bedroom TV, Wohnzimmer",
        ) { places.oneCalled("kitchen") }
        assertError(
            AppFunctionInvalidArgumentException::class,
            AssistantError.SEVERAL_DEVICES,
            "Bedroom TV, deviceId id-Bedroom TV",
            "Wohnzimmer, deviceId id-Wohnzimmer",
        ) { places.oneCalled("television") }
        assertError(AppFunctionElementNotFoundException::class, AssistantError.DEVICE_NOT_FOUND) {
            emptyList<WatchPlace>().oneCalled("television")
        }
    }

    @Test
    fun `a device that can't be reached is told apart from one that doesn't exist, with what to do`() {
        val off = place("Wohnzimmer", reachable = false, kind = WatchPlaceKind.AIRPLAY)

        assertSame(off, listOf(off).oneCalled("Apple TV"))
        assertTrue("Open Quay there" in off.whyUnreachable().orEmpty() && "Mac mini" in off.whyUnreachable().orEmpty())
        assertNull(place("Bedroom TV").whyUnreachable())
    }

    @Test
    fun `a pause is told from loading, an interruption, the end and a failure`() {
        fun state(phase: PlaybackPhase, wanted: Boolean) = PlaybackStatus(phase, playWhenReady = wanted).asState()

        assertEquals(STATE_PLAYING, state(PlaybackPhase.PLAYING, true))
        assertEquals(STATE_PAUSED, state(PlaybackPhase.PAUSED, false))
        assertEquals(STATE_INTERRUPTED, state(PlaybackPhase.PAUSED, true))
        assertEquals(STATE_LOADING, state(PlaybackPhase.LOADING, true))
        assertEquals(STATE_PAUSED, state(PlaybackPhase.LOADING, false))
        assertEquals(STATE_ENDED, state(PlaybackPhase.ENDED, true))
        assertEquals(STATE_FAILED, state(PlaybackPhase.FAILED, true))
    }

    @Test
    fun `a television offers assistants nothing`() {
        val app = RuntimeEnvironment.getApplication()
        val service = ComponentName(app, APP_FUNCTION_SERVICE)
        // Named as the manifest names it.
        app.packageManager.getServiceInfo(service, PackageManager.MATCH_DISABLED_COMPONENTS)

        withdrawAppFunctions(app)

        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            app.packageManager.getComponentEnabledSetting(service),
        )
    }

    @Test
    fun `a phone offers them its functions from Android 16`() {
        val resources = RuntimeEnvironment.getApplication().resources
        assertEquals(ROBOLECTRIC_SDK >= 36, resources.getBoolean(R.bool.app_functions))
    }
}
