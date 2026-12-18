package quay.ui.shared.connect

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlinx.coroutines.cancel
import quay.api.generated.models.SendConnectCommandInputBody
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The open bar's pages: what plays, with its volume and its device, and the devices behind that device's row. */
@OptIn(ExperimentalTestApi::class)
internal class ConnectPagesTest : ConnectOverlayHarness() {
    @Test
    fun `while something plays the bar opens on its volume and device, whose row leads to the devices and back`() {
        for (wide in listOf(false, true)) {
            runDesktopComposeUiTest(if (wide) 1100 else 420, if (wide) 800 else 860) {
                val f = overlay(wide, playback = arrival.copy(volume = 0.8))
                expand(f)
                assertTrue(exists(MAIN_PAGE_TAG) && exists(VOLUME_TAG), "wide=$wide: the first page shows")
                assertTrue(!exists(PICK_LIST_TAG), "wide=$wide: the devices wait behind their row")
                onNodeWithTag(DEVICES_ROW_TAG).performClick()
                waitUntil(timeoutMillis = 3_000) { exists(PICK_LIST_TAG) && !exists(MAIN_PAGE_TAG) }
                onNodeWithTag(PAGE_BACK_TAG).performClick()
                waitUntil(timeoutMillis = 3_000) { exists(MAIN_PAGE_TAG) && !exists(PICK_LIST_TAG) }
                assertTrue(f.host.expanded, "wide=$wide: back to the first page, still open")
                f.scope.cancel()
            }
        }
    }

    @Test
    fun `back goes from the devices to the first page, and then closes the bar`() {
        val back = Back()
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false, back = back)
            open(f)
            back.press()
            waitUntil(timeoutMillis = 3_000) { exists(MAIN_PAGE_TAG) }
            assertTrue(f.host.expanded, "the first back only left the devices")
            back.press()
            awaitClosed(f)
            // Opened again, the bar starts on its first page.
            expand(f)
            assertTrue(exists(MAIN_PAGE_TAG))
            f.scope.cancel()
        }
    }

    @Test
    fun `a device that reports no volume, as a TV over AirPlay, gets no slider`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false, playback = arrival.copy(volume = null))
        expand(f)
        assertTrue(exists(MAIN_PAGE_TAG) && exists(DEVICES_ROW_TAG), "the first page shows its device")
        assertTrue(!exists(VOLUME_TAG), "no slider for a level the device would not take")
        f.scope.cancel()
    }

    @Test
    fun `the slider sets the volume of the device that plays`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false, playback = arrival.copy(volume = 0.8))
        expand(f)
        onNodeWithTag(VOLUME_TAG).performSemanticsAction(SemanticsActions.SetProgress) { it(0.3f) }
        waitUntil(timeoutMillis = 3_000) { f.sent(SendConnectCommandInputBody.Action.VOLUME).isNotEmpty() }
        val (to, body) = f.sent(SendConnectCommandInputBody.Action.VOLUME).last()
        assertEquals("tv", to)
        assertEquals(0.3, body.volume!!, 0.001)
        assertTrue(f.host.expanded, "setting the volume keeps the bar open")
        f.scope.cancel()
    }

    @Test
    fun `with nothing playing the bar opens straight into the devices`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false, playback = null)
        expand(f)
        assertTrue(exists(PICK_LIST_TAG), "the devices show at once")
        assertTrue(!exists(MAIN_PAGE_TAG) && !exists(PAGE_BACK_TAG), "no first page to go back to")
        f.scope.cancel()
    }
}
