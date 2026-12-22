package quay.desktop

import quay.ui.shared.navigation.QuayRoute
import quay.ui.shared.restore.SavedPlayer
import quay.ui.shared.restore.UiStateKeeper
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Mac keeps each profile's saved UI in a file of its own, and a quit (SIGTERM) saves it on the way down. */
class DesktopUiStateTest {
    private val dir: File = Files.createTempDirectory("quay-ui-state-test").toFile()
    private val storage = DesktopUiStateStorage(dir)

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun eachProfileKeepsItsOwnFile() {
        storage.write("profile-a", "a", 1)
        storage.write("profile-b", "b", 2)
        storage.write("profile-a", "a2", 3)
        assertEquals("a2", storage.read("profile-a"))
        assertEquals("b", storage.read("profile-b"))
        assertNull(storage.read("profile-c"))
        assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".tmp") }, "a temporary file stayed behind")
    }

    @Test
    fun aProfileIdCannotReachOutsideTheFolder() {
        storage.write("../../escape", "x", 1)
        assertEquals("x", storage.read("../../escape"))
        assertTrue(dir.listFiles().orEmpty().all { it.parentFile == dir })
        assertFalse(File(dir.parentFile.parentFile, "escape.json").exists())
    }

    @Test
    fun theShutdownHookSavesWhereTheAppStood() {
        val clock = { 10_000L }
        val keeper = UiStateKeeper(storage, "profile", clock)
        keeper.setStack(listOf(QuayRoute.Home, QuayRoute.TitleDetail("show")))
        keeper.updatePlayer(SavedPlayer("show", "e1", "v1", "Show", "S1 E1", 61_000L, playing = true))
        // As the JVM's shutdown hook does on SIGTERM, from another thread.
        val hook = Thread { keeper.saveAndFreeze() }
        hook.start()
        hook.join()
        keeper.playerClosed("v1")

        val reopened = UiStateKeeper(storage, "profile") { 40_000L }
        assertEquals(listOf(QuayRoute.Home, QuayRoute.TitleDetail("show")), reopened.initialStack)
        val playback = assertNotNull(reopened.takeRestoredPlayback())
        assertTrue(playback.autoplay, "reopened 30 s after the fleet quit it")
        assertEquals(61.0, playback.request.startPositionSeconds)
    }

    @Test
    fun aDamagedFileStartsOnHome() {
        File(dir, "profile.json").writeText("""{"version":1,"pages":[""")
        val keeper = UiStateKeeper(storage, "profile")
        assertNull(keeper.restored)
        assertEquals(listOf<QuayRoute>(QuayRoute.Home), keeper.initialStack)
    }

    @Test
    fun aWriteNumberedBeforeOneAlreadyWrittenIsDropped() {
        storage.write("profile", "final", 7)
        storage.write("profile", "earlier", 6)
        assertEquals("final", storage.read("profile"))
        assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".tmp") }, "a temporary file stayed behind")
    }

    @Test
    fun aSaveOverlappingTheShutdownHookNeverReplacesWhatTheHookWrote() {
        val clock = { 10_000L }
        val keeper = UiStateKeeper(storage, "profile", clock)
        keeper.updatePlayer(SavedPlayer("show", "e1", "v1", "Show", "S1 E1", 61_000L, playing = true))
        // The main thread saves over and over while the hook runs, as a playing video does.
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val main = Thread {
            var position = 61_000L
            while (running.get()) {
                position += 1_000L
                keeper.updatePlayer(
                    SavedPlayer(
                        "show",
                        "e1",
                        "v1",
                        "Show",
                        "S1 E1",
                        position,
                        playing =
                        position % 2_000L == 0L,
                    ),
                )
            }
        }
        main.start()
        Thread.sleep(50)
        val hook = Thread { keeper.saveAndFreeze() }
        hook.start()
        hook.join(2_000)
        Thread.sleep(50)
        running.set(false)
        main.join()

        val saved = assertNotNull(UiStateKeeper(storage, "profile") { 20_000L }.restored)
        assertEquals(10_000L, saved.exitedAtMs, "a save after the hook replaced the state it froze")
    }

    @Test
    fun theExitIsTheProcessEndNotTheWindowClose() {
        var now = 10_000L
        val keeper = UiStateKeeper(storage, "profile") { now }
        keeper.updatePlayer(SavedPlayer("show", "e1", "v1", "Show", "S1 E1", 61_000L, playing = true))
        // The window closes, downloads keep Quay running for five minutes, then it ends.
        keeper.saveAndFreeze()
        now += 300_000L
        keeper.playerClosed("v1")
        keeper.saveAndFreeze()

        val reopened = UiStateKeeper(storage, "profile") { now + 20_000L }
        val playback = assertNotNull(reopened.takeRestoredPlayback())
        assertTrue(playback.autoplay, "reopened 20 s after the process ended")
    }
}
