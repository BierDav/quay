package quay.ui.shared

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import kotlinx.coroutines.runBlocking
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.tv.TvPlayerDock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What a set of TV screens calls its places, as the start of what is read out there, and where it differs from the
 * other set on purpose.
 */
internal class TvPlaces(
    /** The big picture's button that opens its title, and where Home starts. */
    val homeStart: String,
    /** The key from a series' watch button to its trailer. */
    val toTrailer: Key,
    /** Whether the pages of titles have the rail beside them. */
    val railOnTitles: Boolean,
    /** Whether Right from the rail leads to the card the remote left, not to the one nearest to the rail. */
    val railReturns: Boolean,
    /** Whether Back from another destination leads to the item the remote left on Home, not to Home's start. */
    val homeRemembers: Boolean,
)

/**
 * What each key of a TV's remote does: Android TV's rules, for whichever set of screens [app] shows. The shared pages
 * run them here. Android TV's own (`ui:tv`) follow the same ones: they need only another [app] and other [places].
 */
@OptIn(ExperimentalTestApi::class)
abstract class TvRules : TvAppTest() {
    internal abstract val places: TvPlaces

    /** The app with these profiles once Home's button has focus, and [dock] for its player. */
    internal abstract fun app(dock: TvPlayerDock? = null, body: ComposeUiTest.() -> Unit)

    /** From Home to the page of a series that has been started, with the remote on its watch button. */
    internal abstract fun ComposeUiTest.openSeries()

    @Test
    fun `Left from a row's first card leads to the rail's open destination`() = app {
        for (row in listOf("Test Show", FURTHER_DOWN)) {
            pressUntil(Key.DirectionDown) { it.startsWith(row) }
            assertEquals("Home", toRail(), "from $row")
            press(Key.DirectionRight)
        }
        open("Search")
        press(Key.DirectionDown)
        assertEquals("Search", toRail())
        open("Account")
        assertEquals("Account", toRail())
    }

    @Test
    fun `Right from the rail leads back to where the remote was`() = app {
        pressUntil(Key.DirectionDown) { it.startsWith(FURTHER_DOWN) }
        val card = focusedBounds()
        toRail()
        press(Key.DirectionRight)
        assertFalse(focusedLabel() in Rail, focusedLabel())
        if (places.railReturns) assertEquals(card, focusedBounds())
    }

    @Test
    fun `the rail stops at both ends`() = app {
        press(Key.DirectionDown)
        toRail()
        for (key in listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft)) {
            repeat(Rail.size) {
                press(key)
                assertTrue(focusedLabel() in Rail, "$key leads to ${focusedLabel()}")
            }
        }
    }

    @Test
    fun `OK on the open destination leads into its page`() = app {
        press(Key.DirectionDown)
        val card = focusedLabel()
        toRail()
        press(Key.Enter)
        assertEquals(card, focusedLabel())
        open("Account")
        assertTrue(focusedLabel().startsWith("Ada"), focusedLabel())
        toRail()
        press(Key.Enter)
        assertTrue(focusedLabel().startsWith("Ada"), focusedLabel())
    }

    @Test
    fun `Back on Home leads to its top, then to the rail, and only then out of the app`() = app {
        pressUntil(Key.DirectionDown) { it.startsWith(FURTHER_DOWN) }
        back()
        waitForFocus(places.homeStart)
        assertEquals(0, exits)
        back()
        assertEquals("Home", focusedLabel())
        assertEquals(0, exits)
        back()
        assertEquals(1, exits)
    }

    @Test
    fun `Back from the rail further down leads to Home's top too`() = app {
        pressUntil(Key.DirectionDown) { it.startsWith(FURTHER_DOWN) }
        toRail()
        back()
        waitForFocus(places.homeStart)
        assertEquals(0, exits)
    }

    @Test
    fun `Back on another destination leads to Home, from its rail too`() = app {
        for (destination in listOf("Search", "Account")) {
            for (fromRail in listOf(false, true)) {
                // The rail opens from the first row's first card.
                open(destination)
                if (fromRail) toRail()
                back()
                waitForFocus(if (places.homeRemembers) "Test Show" else places.homeStart)
                assertEquals(0, exits, "$destination, from its rail: $fromRail")
            }
        }
    }

    @Test
    fun `Back on Home brings a docked player back once Home shows its top`() {
        val dock = TvPlayerDock()
        app(dock) {
            pressUntil(Key.DirectionDown) { it.startsWith(FURTHER_DOWN) }
            runOnIdle {
                dock.show("Test Show")
                dock.dock()
            }
            waitForIdle()
            back()
            waitForFocus(places.homeStart)
            assertTrue(dock.docked)
            back()
            assertTrue(dock.full)
            assertEquals(0, exits)
        }
    }

    @Test
    fun `Back from a title's page leads to the card that opened it`() = app {
        pressUntil(Key.DirectionDown) { it.startsWith("Test Show") }
        press(Key.DirectionRight)
        val card = focusedBounds()
        assertTrue(focusedLabel().startsWith("Test Movie"), focusedLabel())
        press(Key.Enter)
        waitUntil("the page is open", TIMEOUT_MS) { shows("Trailer") }
        back()
        waitUntil("the card has focus again", TIMEOUT_MS) { focusedBounds() == card }
        assertEquals(0, exits)
    }

    @Test
    fun `Continue watching remembers its card when the rows align at the start`() = app {
        pressUntil(Key.DirectionDown) { it.startsWith("Test Show") }
        val margin = focusedBounds()!!.left
        press(Key.DirectionRight)
        val remembered = focusedLabel()
        assertTrue(!remembered.startsWith("Test Show"), remembered)
        assertEquals(margin, focusedBounds()!!.left)
        press(Key.DirectionDown)
        assertEquals(margin, focusedBounds()!!.left)
        press(Key.DirectionUp)
        // The shared pages' rows have names over their first cards that open them.
        if (focusedLabel().startsWith("Your")) press(Key.DirectionUp)
        assertEquals(remembered, focusedLabel())
    }

    @Test
    fun `a series' rows remember their card`() = app {
        openSeries()
        pressUntil(Key.DirectionDown) { it.contains("Second") }
        press(Key.DirectionRight)
        val episode = focusedLabel()
        pressUntil(Key.DirectionDown) { it.startsWith("Critic") }
        repeat(2) { press(Key.DirectionRight) }
        val review = focusedLabel()
        pressUntil(Key.DirectionDown) { it.contains("Catalog") }
        toFirstCard()
        press(Key.DirectionUp)
        assertEquals(review, focusedLabel())
        // The nearest episode is another one.
        press(Key.DirectionUp)
        assertEquals(episode, focusedLabel())
        press(Key.DirectionDown)
        assertEquals(review, focusedLabel())
    }

    @Test
    fun `Left and Right never lead from one row of a series' page to another`() = app {
        openSeries()
        press(places.toTrailer)
        assertEquals("Trailer", focusedLabel())
        press(Key.DirectionRight)
        assertEquals("Trailer", focusedLabel(), "Right from the trailer")
        pressUntil(Key.DirectionDown) { it.startsWith("Season") }
        repeat(MAX_KEYS / 4) { press(Key.DirectionRight) }
        assertTrue(focusedLabel().startsWith("Season"), "Right from the seasons leads to ${focusedLabel()}")
        repeat(MAX_KEYS / 4) { if (focusedLabel().startsWith("Season")) press(Key.DirectionLeft) }
        if (places.railOnTitles) {
            assertEquals("Home", focusedLabel())
            press(Key.DirectionRight)
        }
        assertTrue(focusedLabel().startsWith("Season"), "Left from the seasons leads to ${focusedLabel()}")
    }

    @Test
    fun `Left from the account page's settings leads to the rail`() = app {
        open("Account")
        press(Key.DirectionUp)
        assertEquals("Settings", focusedLabel())
        press(Key.DirectionRight)
        assertEquals("Settings", focusedLabel())
        press(Key.DirectionLeft)
        assertEquals("Account", focusedLabel())
    }

    @Test
    fun `Back from the settings leads to the open profile`() = app {
        open("Account")
        press(Key.DirectionRight)
        assertTrue(focusedLabel().startsWith("Bob"), focusedLabel())
        press(Key.DirectionUp)
        press(Key.Enter)
        waitUntil("the settings are open", TIMEOUT_MS) { shows("Profiles") }
        back()
        waitForFocus("Ada")
        assertEquals(0, exits)
    }

    /** From anywhere on a page along its row to the rail; what has focus there. */
    internal fun ComposeUiTest.toRail(): String {
        // A field keeps Left for its cursor.
        if (focusedLabel().startsWith("Search")) press(Key.DirectionDown)
        pressUntil(Key.DirectionLeft) { it in Rail }
        return focusedLabel()
    }

    /** Along the row to its first card. */
    private fun ComposeUiTest.toFirstCard() {
        var at = focusedLabel()
        repeat(MAX_KEYS) {
            press(Key.DirectionLeft)
            if (focusedLabel() in Rail) press(Key.DirectionRight)
            if (focusedLabel() == at) return
            at = focusedLabel()
        }
    }

    /** Opens the rail's [destination], from Home's or another destination's first row. */
    internal fun ComposeUiTest.open(destination: String) {
        // Android TV's big picture turns with Left.
        if (focusedLabel().startsWith(places.homeStart)) press(Key.DirectionDown)
        toRail()
        repeat(Rail.size) { press(Key.DirectionUp) }
        pressUntil(Key.DirectionDown, destination)
        press(Key.Enter)
        waitUntil("the page of $destination has focus", TIMEOUT_MS) { focusedLabel() !in Rail }
    }

    internal fun ComposeUiTest.waitForFocus(label: String) =
        waitUntil("$label has focus, not ${focusedLabel()}", TIMEOUT_MS) { focusedLabel().startsWith(label) }

    internal val profiles = run {
        val ada = ProfileChoice(PROFILE, "Ada", "https://quay.test")
        DeviceProfiles(listOf(ada, ProfileChoice("bob", "Bob", "https://quay.test")), NoProfileActions)
    }

    /** More films, seasons and reviews, so every row has cards to move along. */
    internal fun seedMore() = runBlocking {
        addTitles("Film", 8, year = 2020)
        for (film in 1..6) {
            store.powerSync.execute(
                "INSERT INTO title_preferences (id, profile_id, title_id, watchlisted, watched, rating, created_at, " +
                    "updated_at) VALUES ('watch-$film', '$PROFILE', 'Film-0$film', 1, 0, NULL, '$TS', '$TS')",
            )
        }
        for (season in 2..3) {
            store.powerSync.execute(
                "INSERT INTO seasons (id, title_id, number, name, overview, created_at, updated_at) " +
                    "VALUES ('season-$season', '$SHOW', $season, '{}', '{}', '$TS', '$TS')",
            )
            store.powerSync.execute(
                """
                INSERT INTO episodes (id, season_id, title_id, number, name, overview, created_at, updated_at)
                VALUES ('episode-$season', 'season-$season', '$SHOW', 1, '{"en":"Later $season"}', '{}', '$TS', '$TS')
                """.trimIndent(),
            )
        }
        platform = FakePlatform(mockApi(reviews = { Reviews }))
    }

    internal companion object {
        /** A card further down on Home, the first of its row. */
        const val FURTHER_DOWN = "Night Watch"

        private val Reviews = (1..4).joinToString(",", """{"items":[""", "]}") {
            """{"id":"r$it","author":"Critic $it","text":"Review $it.","rating":7.0,
                "createdAt":"2025-01-0${it}T10:00:00Z","url":"https://example.test/r$it","spoilers":false}"""
        }
    }
}

private object NoProfileActions : ProfileActions {
    override fun pick(profile: ProfileChoice) = Unit
    override fun add() = Unit
    override fun setDefault(profile: ProfileChoice?) = Unit
    override fun signOut(profile: ProfileChoice) = Unit
}

/** The rules for the shared pages, which the Samsung TV app and the browser app on a TV show. */
@OptIn(ExperimentalTestApi::class)
class SharedTvRulesTest : TvRules() {
    override val places = TvPlaces(
        homeStart = "Continue watching, S1",
        toTrailer = Key.DirectionUp,
        railOnTitles = true,
        railReturns = true,
        homeRemembers = false,
    )

    override fun app(dock: TvPlayerDock?, body: ComposeUiTest.() -> Unit) {
        seedMore()
        tvTest(WIDTH, profiles, dock = dock, body = body)
    }

    override fun ComposeUiTest.openSeries() = openTitle()

    @Test
    fun `Left from the actions, the season and Back leads to the rail, and Right returns to them`() = app {
        openSeries()
        for ((key, place) in listOf(
            Key.DirectionDown to "Watchlist",
            Key.DirectionDown to "Season",
            Key.DirectionUp to "Back",
        )) {
            pressUntil(key) { it.startsWith(place) }
            press(Key.DirectionLeft)
            assertEquals("Home", focusedLabel(), "Left from $place")
            press(Key.DirectionRight)
            assertTrue(focusedLabel().startsWith(place), "Right returns to ${focusedLabel()}, not to $place")
        }
        // The page's details, its last item, have no name of their own.
        repeat(MAX_KEYS / 2) { press(Key.DirectionDown) }
        val details = focusedBounds()
        press(Key.DirectionLeft)
        assertEquals("Home", focusedLabel())
        press(Key.DirectionRight)
        assertEquals(details, focusedBounds())
    }

    @Test
    fun `Left from a category's first column leads to the rail, and Right from its last row stays`() = app {
        pressUntil(Key.DirectionDown, "Your library")
        press(Key.Enter)
        waitForFocus("Back")
        pressUntil(Key.DirectionDown) { it.startsWith("Film") }
        val card = focusedLabel()
        press(Key.DirectionLeft)
        assertEquals("Home", focusedLabel())
        press(Key.DirectionRight)
        assertEquals(card, focusedLabel())
        val last = mutableListOf(focusedLabel())
        repeat(MAX_KEYS) {
            press(Key.DirectionRight)
            last += focusedLabel()
        }
        assertEquals(last[last.lastIndex - 1], last.last())
        back()
        waitForFocus("Your library")
    }

    @Test
    fun `Back closes only a card's menu, further down on Home too`() = app {
        pressUntil(Key.DirectionDown) { it.startsWith(FURTHER_DOWN) }
        val card = focusedBounds()
        press(Key.Menu)
        assertTrue(focusedBounds() != card, "the menu has focus")
        back()
        waitUntil("the card has focus again", TIMEOUT_MS) { focusedBounds() == card }
        assertEquals(0, exits)
    }

    @Test
    fun `Back closes only the dialog that asks before signing out`() = app {
        open("Account")
        press(Key.DirectionUp)
        press(Key.Enter)
        waitForFocus("Back")
        press(Key.DirectionDown)
        pressUntil(Key.DirectionRight, "Sign out")
        press(Key.Enter)
        waitForFocus("Cancel")
        back()
        waitForFocus("Sign out")
        assertTrue(onAllNodesWithText("Cancel").fetchSemanticsNodes().isEmpty())
        assertTrue(shows("Profiles"))
    }
}
