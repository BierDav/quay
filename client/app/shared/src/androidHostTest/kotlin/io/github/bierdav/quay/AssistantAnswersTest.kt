package io.github.bierdav.quay

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import androidx.appfunctions.AppFunctionNotSupportedException
import io.github.bierdav.quay.shared.R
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
import quay.ui.shared.assistant.AskedProfile
import quay.ui.shared.assistant.TitleChoice
import quay.ui.shared.connect.WatchPlace
import quay.ui.shared.connect.WatchPlaceKind
import quay.ui.shared.screens.ProfileChoice
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
    fun `a title is told by its name in the owner's language and its year, and nothing more about it`() {
        assertEquals(
            LibraryTitle(
                titleId = "kevin",
                kind = KIND_FILM,
                name = "Kevin – Allein zu Haus",
                year = 1990,
                playable = true,
            ),
            homeAlone.asLibraryTitle("de"),
        )
        assertEquals("Home Alone", homeAlone.asLibraryTitle("en").name)
        assertEquals(false, animated.asLibraryTitle("en").playable)
        assertEquals(KIND_SERIES, show.asLibraryTitle("en").kind)
    }

    @Test
    fun `a choice is passed on, and anything else says what to do about it`() {
        val ready = TitleChoice.Ready(homeAlone, null, PlaybackRequest("kevin", null, "v", "Home Alone", null))
        assertSame(ready, ready.orThrow("home alone", "de"))

        assertError(AppFunctionElementNotFoundException::class, AssistantError.TITLE_NOT_FOUND, "Die Hard") {
            TitleChoice.NoSuchTitle.orThrow("Die Hard", "de")
        }
        assertError(
            AppFunctionInvalidArgumentException::class,
            AssistantError.SEVERAL_TITLES,
            "one: Der Grinch (2000), titleId grinch-2000; Der Grinch (2018), titleId grinch-2018.",
        ) { TitleChoice.SeveralTitles(listOf(grinch, animated)).orThrow("Der Grinch", "de") }
        assertError(AppFunctionNotSupportedException::class, AssistantError.NOT_PLAYABLE, "Der Grinch", "(2018)") {
            TitleChoice.NotAvailable(animated).orThrow("grinch-2018", "de")
        }
        assertError(AppFunctionElementNotFoundException::class, AssistantError.EPISODE_NOT_FOUND, "seasons 1, 2, 3") {
            TitleChoice.NoSuchEpisode(show, listOf(1, 2, 3)).orThrow("Dark", "de")
        }
        assertError(AppFunctionInvalidArgumentException::class, AssistantError.SEASON_NEEDED, "seasons 1, 2, 3") {
            TitleChoice.SeasonNeeded(show, listOf(1, 2, 3)).orThrow("Dark", "de")
        }
        assertError(AppFunctionInvalidArgumentException::class, AssistantError.NOT_A_SERIES, "Kevin – Allein zu Haus") {
            TitleChoice.NotAShow(homeAlone).orThrow("Home Alone", "de")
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
    fun `whose request it is is asked about with the profiles' names alone, never guessed`() {
        val ada = ProfileChoice("id-1", "Ada", "https://quay.example")
        val bea = ProfileChoice("id-2", "Bea", "https://quay.example")
        val all = listOf(ada, bea)

        assertSame(ada, AskedProfile.One(ada).orThrow("ada", all))
        assertError(AppFunctionInvalidArgumentException::class, AssistantError.PROFILE_NOT_CHOSEN, ": Ada, Bea.") {
            AskedProfile.NotChosen.orThrow("", all)
        }
        assertError(
            AppFunctionElementNotFoundException::class,
            AssistantError.PROFILE_NOT_FOUND,
            "\"Cem\". There are: Ada, Bea.",
        ) { AskedProfile.NoSuchProfile.orThrow("Cem", all) }
        assertError(AppFunctionInvalidArgumentException::class, AssistantError.SEVERAL_PROFILES, "one: Ada, Bea.") {
            AskedProfile.SeveralProfiles(all).orThrow("a", all)
        }
        assertError(
            AppFunctionInvalidArgumentException::class,
            AssistantError.SEVERAL_PROFILES,
            "\"kitchen\"",
            "that profile: Ada, Bea.",
        ) { AskedProfile.SeveralOwners(all).orThrow("kitchen", all) }
        assertError(
            AppFunctionElementNotFoundException::class,
            AssistantError.DEVICE_NOT_FOUND,
            "\"garage\". There are: Bedroom TV.",
        ) { AskedProfile.NoSuchDevice(listOf(place("Bedroom TV"), place("Bedroom TV"))).orThrow("garage", all) }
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
    fun `only a player that plays is said to play`() {
        fun start(phase: PlaybackPhase) = PlaybackStatus(phase, playWhenReady = true).asStart()

        assertEquals(START_PLAYING, start(PlaybackPhase.PLAYING))
        // Loading, trying again after an error, or silent while another app has the sound.
        for (phase in listOf(PlaybackPhase.LOADING, PlaybackPhase.FAILED, PlaybackPhase.PAUSED)) {
            assertEquals(START_READY_TO_OPEN, start(phase), "$phase")
        }
    }

    @Test
    fun `a paused player plays on where it is seen, and out of sight only once it is opened`() {
        val paused = PlaybackStatus(PlaybackPhase.PAUSED, playWhenReady = false)

        assertTrue(paused.mayPlayOn(inView = true, casting = false))
        assertTrue(paused.mayPlayOn(inView = false, casting = true), "a television shows it")
        assertFalse(paused.mayPlayOn(inView = false, casting = false))
        assertTrue(paused.copy(playWhenReady = true).mayPlayOn(inView = false, casting = false), "it plays already")
    }

    @Test
    fun `the media session changes only where there are assistants to read it`() {
        assertTrue(sessionTellsPauses(tv = false, sdk = 36))
        assertFalse(sessionTellsPauses(tv = false, sdk = 35))
        assertFalse(sessionTellsPauses(tv = true, sdk = 36))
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

    @Test
    fun `the app carries the list of its functions`() {
        val list = checkNotNull(javaClass.getResource("/assets/quay_app_functions.xml")).readText()
        assertTrue("searchLibrary" in list)
    }
}
