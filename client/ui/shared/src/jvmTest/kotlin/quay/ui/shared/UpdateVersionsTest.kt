@file:OptIn(OverdubInternalApi::class, OverdubCompilerApi::class)

package quay.ui.shared

import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubCompilerApi
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.OverdubInternalApi
import at.quickme.overdub.PatchError
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.SharedSettingsScreen
import quay.ui.shared.screens.versionSettings
import quay.ui.theme.QuayTheme
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class UpdateVersionsTest {
    private val directory = Files.createTempDirectory("quay-versions").toFile()
    private val handler = Thread.getDefaultUncaughtExceptionHandler()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/${Host.hostId}/") { request ->
            val response = when (request.requestURI.path.substringAfterLast('/')) {
                "versions" -> "0.1.527 1234abcd $FILE\n0.1.528 789abcde $BAD\n".encodeToByteArray()
                FILE -> Base64.decode(SIGNED)
                else -> "unsigned".encodeToByteArray()
            }
            request.sendResponseHeaders(200, response.size.toLong())
            request.responseBody.use { it.write(response) }
        }
        start()
    }

    private fun start(version: String = "0.1.526", withUi: Boolean = true): UpdateVersions {
        Overdub.uninstall(force = true)
        Thread.setDefaultUncaughtExceptionHandler(handler)
        return UpdateVersions(directory, version, Host, listOf(KEY), "http://127.0.0.1:${server.address.port}")
            .also { it.start(withUi) }
    }

    @AfterTest
    fun clean() {
        versionSettings = null
        Thread.setDefaultUncaughtExceptionHandler(handler)
        server.stop(0)
        Overdub.uninstall(force = true)
        directory.deleteRecursively()
    }

    @Test
    fun `a signed pin survives a restart and a failed replacement but not a different nightly`() = runBlocking {
        val versions = start()
        val updates = versions.available()
        assertEquals(listOf("0.1.528", "0.1.527"), updates.map { it.version })
        versions.choose("0.1.527", updates)
        assertNull(Overdub.active)
        assertFailsWith<PatchError> { versions.choose("0.1.528", updates) }
        assertEquals("0.1.527", versions.selected.value)
        val pinned = start()
        assertEquals("0.1.527", Overdub.active?.label)
        pinned.worked()
        // Android notifies us again when an already healthy process comes back to the foreground.
        pinned.opened()
        assertEquals("0.1.527", start().initial)
        assertNull(start(version = "0.1.529").initial)
        assertNull(Overdub.active)
        pinned.choose(pinned.bundled, emptyList())
        val bundled = start()
        assertEquals(bundled.bundled, bundled.initial)
        assertNull(Overdub.active)
        bundled.choose(null, emptyList())
        assertNull(start().initial)
    }

    @Test
    fun `a canceled download cannot change the version after leaving settings`() = runBlocking {
        val versions = start()
        val updates = versions.available()
        val download = launch(start = CoroutineStart.LAZY) { versions.choose("0.1.527", updates) }
        server.createContext("/${Host.hostId}/$FILE") { request ->
            download.cancel()
            val response = Base64.decode(SIGNED)
            request.sendResponseHeaders(200, response.size.toLong())
            request.responseBody.use { it.write(response) }
        }
        download.join()
        assertTrue(download.isCancelled)
        assertNull(start().initial)
    }

    @Test
    fun `background work leaves a pin alone and an unsuccessful UI start rolls it back`() = runBlocking {
        val versions = start()
        versions.choose("0.1.527", versions.available())
        start(withUi = false)
        val foreground = start(withUi = false)
        assertEquals("0.1.527", foreground.initial)
        foreground.opened()
        val recovered = start()
        assertTrue(recovered.rolledBack)
        assertNull(Overdub.active)
        assertEquals(recovered.bundled, start().initial)
    }

    @Test
    fun `a pin that crashes before the first activity is rolled back and the crash is forwarded`() = runBlocking {
        val versions = start()
        versions.choose("0.1.527", versions.available())
        val crash = IllegalStateException("before onActivityStarted")
        var reported: Throwable? = null
        Thread.setDefaultUncaughtExceptionHandler { _, error -> reported = error }
        UpdateVersions(directory, versions.bundled, Host, listOf(KEY), "").start(withUi = false)
        Thread.getDefaultUncaughtExceptionHandler().uncaughtException(Thread.currentThread(), crash)
        assertEquals(crash, reported)
        assertTrue(start().rolledBack)
        assertNull(Overdub.active)
    }

    @Test
    fun `seven presses of OK reveal compatible updates and Apply installs the choice on restart`() =
        runDesktopComposeUiTest(960, 540) {
            val versions = start()
            versionSettings = { VersionSettings(versions, versions.bundled) }
            val profiles = DeviceProfiles(
                emptyList(),
                object : ProfileActions {
                    override fun pick(profile: ProfileChoice) = Unit
                    override fun add() = Unit
                    override fun setDefault(profile: ProfileChoice?) = Unit
                    override fun signOut(profile: ProfileChoice) = Unit
                },
            )
            setContent {
                QuayTheme { SharedSettingsScreen(profiles, onBack = {}) }
            }
            val footer = onNodeWithText("Quay 0.1.526")
            footer.requestFocus()
            repeat(6) { footer.performKeyInput { pressKey(Key.Enter) } }
            onNodeWithText("Developer options").assertDoesNotExist()
            footer.performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("0.1.527").fetchSemanticsNodes().isNotEmpty() }
            val automatic = onNodeWithText("Automatic updates")
            automatic.assertIsSelected().assertIsFocused()
            automatic.performKeyInput { repeat(3) { pressKey(Key.DirectionDown) } }
            onNodeWithText("0.1.527").performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("0.1.527").assertIsSelected()
            waitForIdle()
            val image = (this as SkikoComposeUiTest).captureToImage()
            val png = Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
            val screenshots = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }
            File(screenshots, "update-versions.png").writeBytes(requireNotNull(png).bytes)
            onNodeWithText("0.1.527").performKeyInput {
                pressKey(Key.DirectionDown)
                pressKey(Key.DirectionRight)
            }
            onNodeWithText("Apply").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { versions.selected.value == "0.1.527" }
            onNodeWithText("Restart Quay to apply your choice.").assertExists()
            assertNull(Overdub.active)
            start()
            assertEquals("0.1.527", Overdub.active?.label)
        }

    private object Host : OverdubHost() {
        override val hostId = "b47a458107cb9595"
        override val nFns = 4

        override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) = error("No native calls")

        override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int) = error("No native calls")
    }

    // Overdub beta.11 CLI, disposable key. The only function, message(), changes from "Bundled" to "First update".
    private companion object {
        const val FILE = "7d56f1895e49c50caf0e1190f97b808f.ovd"
        const val BAD = "00000000000000000000000000000000.ovd"
        const val KEY = "BNwOeitvA2zJNwwDxgwaWn7JJWEKa2FX+t3IF9oVUywyvADIsJKdmagmtOIY3Nob6Xf33eOKTlM+JanhJ2h7Hls="
        const val SIGNED =
            "T1ZEUwBGMEQCIHhieyKFqRt4doemERn9bS25GVSJffwoP9sUVcl5CnCFAiBow0Su/hE5N+ZyRglwfLBrQ6+Tx/T7" +
                "t92GF9NZRG4ggQAAAaLXTDQ6T1ZEMQwQYjQ3YTQ1ODEwN2NiOTU5NQcwLjEuNTI3BhgvbWVzc2FnZSgpOmtvdGxp" +
                "bi5TdHJpbmcKTWVzc2FnZS5rdAxGaXJzdCB1cGRhdGUAAAIAAAACAAwKAAToAQDsAQAACAACAAAAAgQGAAAAAAAC" +
                "AgI="
    }
}
