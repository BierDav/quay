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
        storage.write("profile-a", "a")
        storage.write("profile-b", "b")
        storage.write("profile-a", "a2")
        assertEquals("a2", storage.read("profile-a"))
        assertEquals("b", storage.read("profile-b"))
        assertNull(storage.read("profile-c"))
        assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".tmp") }, "a temporary file stayed behind")
    }

    @Test
    fun aProfileIdCannotReachOutsideTheFolder() {
        storage.write("../../escape", "x")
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
}
