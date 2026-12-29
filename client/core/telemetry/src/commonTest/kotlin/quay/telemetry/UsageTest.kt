package quay.telemetry

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import quay.api.generated.models.ClientTelemetry
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class UsageTest {
    private class Metric(val name: String, val value: Double, val attributes: Map<String, Any>, val user: String?)

    private val metrics = mutableListOf<Metric>()
    private val sink = object : TelemetrySink {
        var user: TelemetryAccount? = null

        override fun distribution(name: String, value: Double, unit: String, attributes: Map<String, Any>) {
            metrics += Metric(name, value, attributes, user?.name)
        }

        override fun problem(kind: String, title: String, attributes: Map<String, Any>) = Unit

        override fun user(account: TelemetryAccount?) {
            user = account
        }

        override fun close() = Unit
    }
    private val shares = MutableStateFlow(true)
    private val alice = account("Alice", shares)

    @AfterTest
    fun stop() {
        Usage.appShown(false)
        Usage.clock = TimeSource.Monotonic
        Telemetry.use(null)
    }

    @Test
    fun aServerThatDoesNotAskForItGetsNothing() = runTest {
        follow(MutableStateFlow(alice), collects = false)
        Usage.appShown(true)
        Usage.feature("download")
        advanceTimeBy(10.minutes)
        assertFalse(Usage.offered.value)
        assertEquals(emptyList(), metrics.map { it.name })
    }

    @Test
    fun aProfileThatTurnedItOffIsNotReported() = runTest {
        shares.value = false
        follow(MutableStateFlow(alice))
        Usage.appShown(true)
        Usage.feature("download")
        advanceTimeBy(10.minutes)
        assertTrue(Usage.offered.value, "there is a switch to turn it on again")
        assertEquals(emptyList(), metrics.map { it.name })
    }

    @Test
    fun turningItOffEndsItAtOnce() = runTest {
        follow(MutableStateFlow(alice))
        Usage.feature("download", "film")
        shares.value = false
        runCurrent()
        Usage.feature("watchlist")
        assertEquals(listOf("download"), metrics.map { it.attributes["feature"] })
        assertEquals("film", metrics.single().attributes["detail"])
    }

    @Test
    fun aSessionLastsWhileTheAppIsInSight() = runTest {
        follow(MutableStateFlow(alice))
        Usage.appShown(true)
        runCurrent()
        advanceTimeBy(7.minutes)
        Usage.appShown(false)
        runCurrent()
        advanceTimeBy(60.minutes)
        assertEquals(listOf("usage.session" to 300.0, "usage.session" to 120.0), metrics.map { it.name to it.value })
        assertEquals(listOf<Any?>(true, false), metrics.map { it.attributes["first"] })
    }

    @Test
    fun pagesCountWhileNothingCoversThem() = runTest {
        follow(MutableStateFlow(alice))
        val page = MutableStateFlow(UsageScreen("home"))
        backgroundScope.launch { Usage.screens(page) }
        Usage.appShown(true)
        runCurrent()
        advanceTimeBy(10.seconds)
        Usage.opening("t-1")
        page.value = UsageScreen("title", titleId = "t-1")
        runCurrent()
        Usage.opened("t-1", "Alien")
        advanceTimeBy(5.seconds)
        Usage.playerOpen(true)
        runCurrent()
        advanceTimeBy(90.minutes)
        Usage.playerOpen(false)
        runCurrent()
        val screens = metrics.filter { it.name == "usage.screen" }
        assertEquals(listOf("home" to 10.0, "title" to 5.0), screens.map { it.attributes["screen"] to it.value })
        assertEquals("home", screens.last().attributes["previous"])
        assertEquals("Alien", screens.last().attributes["title.name"])
    }

    @Test
    fun aTitleSaysWhereItWasFoundAndOpensOnce() = runTest {
        follow(MutableStateFlow(alice))
        backgroundScope.launch { Usage.screens(MutableStateFlow(UsageScreen("search"))) }
        runCurrent()
        Usage.picked("results", "alien")
        Usage.opening("t-1")
        Usage.opened("t-1", "Alien")
        // Back from another page.
        Usage.opened("t-1", "Alien")
        val opened = metrics.single { it.name == "usage.title_opened" }.attributes
        assertEquals(
            listOf<Any?>("search", "results", "alien"),
            listOf("from", "from.row", "from.query").map(opened::get),
        )
        assertEquals("Alien", opened["title.name"])
        assertEquals("alien", Usage.originOf("t-1")["from.query"])
        // What was picked counts for one title only.
        Usage.opening("t-2")
        assertEquals(mapOf<String, Any>("from" to "search"), Usage.originOf("t-2"))
    }

    @Test
    fun aSearchCountsOnce() = runTest {
        follow(MutableStateFlow(alice))
        Usage.searched("", 20)
        Usage.searched("alien", 3)
        Usage.searched("alien", 3)
        Usage.searched("xyzzy", 0)
        assertEquals(listOf<Any?>("alien", "xyzzy"), metrics.map { it.attributes["query"] })
        assertEquals(listOf<Any?>(true, false), metrics.map { it.attributes["found"] })
    }

    @Test
    fun anotherProfileStartsAfresh() = runTest {
        val accounts = MutableStateFlow(alice)
        follow(accounts)
        Usage.appShown(true)
        runCurrent()
        Usage.opening("t-1")
        advanceTimeBy(5.seconds)
        accounts.value = account("Bob", MutableStateFlow(false))
        runCurrent()
        advanceTimeBy(10.minutes)
        assertEquals(listOf("usage.session" to "Alice"), metrics.map { it.name to it.user })
        assertEquals(emptyMap(), Usage.originOf("t-1"))
    }

    @Test
    fun whatHappenedWhileItWasOffStaysUnknown() = runTest {
        shares.value = false
        follow(MutableStateFlow(alice))
        Usage.searched("private", 1)
        Usage.picked("results", "private")
        Usage.opening("t-1")
        shares.value = true
        runCurrent()
        Usage.opened("t-1", "Alien")
        assertEquals(emptyMap(), Usage.originOf("t-1"))
        assertEquals(emptyList(), metrics.map { it.name })
    }

    @Test
    fun aPageLeftOpenCountsForEachProfileFromItsOwnStart() = runTest {
        val accounts = MutableStateFlow(alice)
        follow(accounts)
        backgroundScope.launch { Usage.screens(MutableStateFlow(UsageScreen("home"))) }
        Usage.appShown(true)
        runCurrent()
        advanceTimeBy(60.seconds)
        accounts.value = account("Bob", MutableStateFlow(true))
        runCurrent()
        advanceTimeBy(5.minutes)
        runCurrent()
        val bobs = metrics.filter { it.user == "Bob" }
        assertEquals(setOf("usage.session" to 300.0, "usage.screen" to 300.0), bobs.map { it.name to it.value }.toSet())
    }

    @Test
    fun everyReportSaysWhatItRunsOn() = runTest {
        Usage.runsOn("macos", mapOf("os.version" to "27.1", "os.name" to null))
        Usage.speaks("de")
        follow(MutableStateFlow(alice))
        Usage.happened("usage.test")
        assertEquals(
            mapOf<String, Any>("platform" to "macos", "os.version" to "27.1", "app.language" to "de"),
            metrics.single().attributes,
        )
    }

    private fun account(name: String, shares: Flow<Boolean>) =
        TelemetryAccount("https://a.example", "id-$name", name, shares)

    private fun TestScope.follow(accounts: Flow<TelemetryAccount>, collects: Boolean = true) {
        Usage.clock = testTimeSource
        val answer = ClientTelemetry(environment = "test", webDsn = "dsn", usage = collects)
        val setup = TelemetrySetup(
            TelemetryApp.WEB,
            object : TelemetryStore {
                override var saved: String? = null
            },
            ask = { TelemetryAnswer.Server("1", answer) },
            start = { sink },
        )
        backgroundScope.launch { setup.follow(accounts) }
        runCurrent()
    }
}
