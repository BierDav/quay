package quay.desktop

import com.powersync.DatabaseDriverFactory
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import quay.data.di.ActiveProfileHost
import quay.data.profiles.SavedProfile
import quay.data.profiles.SavedProfiles
import quay.ui.shared.screens.ProfileChoice
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Mac's sign-in with several profiles, over the real profile host and PowerSync databases (in a temporary folder),
 * its own preferences node, and a stand-in server that answers sign-out and records who calls it.
 */
class DesktopAuthProfilesTest {
    private val prefs = Preferences.userRoot().node("io/github/bierdav/quay/test-${UUID.randomUUID()}")
    private val dbDir: File = Files.createTempDirectory("quay-auth-test").toFile()
    private val calls = Collections.synchronizedList(mutableListOf<String>())
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            calls +=
                "${exchange.requestMethod} ${exchange.requestURI.path} ${exchange.requestHeaders.getFirst(
                    "Authorization",
                )}"
            val status = if (exchange.requestMethod == "DELETE" &&
                exchange.requestURI.path == "/v1/auth/session"
            ) {
                204
            } else {
                401
            }
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        start()
    }
    private val origin = "http://127.0.0.1:${server.address.port}"
    private val host = ActiveProfileHost()
    private val auth = DesktopAuth(host, DatabaseDriverFactory(), prefs, dbDir)

    private val ada = SavedProfile(origin, UUID.randomUUID().toString(), "Ada", "token-ada")
    private val grace = SavedProfile(origin, UUID.randomUUID().toString(), "Grace", "token-grace")

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        host.close()
        server.stop(0)
        prefs.removeNode()
        dbDir.deleteRecursively()
    }

    @Test
    fun `with several profiles it asks at start, opens only the one picked, and switches back to the picker`() =
        runBlocking<Unit> {
            prefs.put("profiles", SavedProfiles().signedIn(ada).signedIn(grace).encode())
            auth.start()
            val picker = assertIs<DesktopAuthState.ChoosingProfile>(auth.state.value)
            assertEquals(listOf("Ada", "Grace"), picker.profiles.map { it.name })

            auth.choose(ProfileChoice(grace.profileId, grace.name, origin))
            val open = assertIs<DesktopAuthState.SignedIn>(auth.state.value)
            assertEquals("Grace", open.name)
            assertEquals(grace.profileId, open.store.profileId.value)

            // Only Grace reaches the server now; what Ada left running gets no answer with Grace's session.
            assertFailsWith<IOException> { auth.withSignedInApi(ada.profileId) { } }

            auth.switchProfile()
            assertIs<DesktopAuthState.ChoosingProfile>(auth.state.value)
            assertFailsWith<IOException> { auth.withSignedInApi(grace.profileId) { } }
        }

    @Test
    fun `signing one profile out keeps the others, and adding one can go back to the picker`() = runBlocking<Unit> {
        prefs.put("profiles", SavedProfiles().signedIn(ada).signedIn(grace).encode())
        auth.start()
        auth.choose(ProfileChoice(ada.profileId, ada.name, origin))
        auth.signOut()

        // The server heard Ada's sign-out, with her token and nobody else's.
        assertTrue(calls.any { it == "DELETE /v1/auth/session Bearer token-ada" }, "calls: $calls")
        assertTrue(calls.none { it.endsWith("token-grace") }, "calls: $calls")
        val left = assertIs<DesktopAuthState.ChoosingProfile>(auth.state.value)
        assertEquals(listOf("Grace"), left.profiles.map { it.name })
        assertEquals(listOf(grace), SavedProfiles.decode(prefs.get("profiles", null)).profiles)

        auth.addProfile()
        assertTrue(assertIs<DesktopAuthState.SignedOut>(auth.state.value).canGoBack)
        auth.back()
        assertIs<DesktopAuthState.ChoosingProfile>(auth.state.value)
    }

    @Test
    fun `the one session kept before opens by itself and becomes the first profile`() = runBlocking<Unit> {
        prefs.put("server", origin)
        prefs.put("profile", ada.profileId)
        prefs.put("name", ada.name)
        prefs.put("token", ada.token)
        auth.start()

        assertEquals(ada.profileId, assertIs<DesktopAuthState.SignedIn>(auth.state.value).store.profileId.value)
        assertEquals(listOf(ada), SavedProfiles.decode(prefs.get("profiles", null)).profiles)
        assertNull(prefs.get("token", null), "the old single session is not kept twice")
    }
}
