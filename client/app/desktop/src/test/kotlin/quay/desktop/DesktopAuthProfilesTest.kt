package quay.desktop

import com.powersync.DatabaseDriverFactory
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import quay.data.di.ActiveProfileHost
import quay.data.profiles.SavedAvatar
import quay.data.profiles.SavedProfile
import quay.data.profiles.SavedProfiles
import quay.ui.shared.screens.ProfileChoice
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.UUID
import java.util.prefs.AbstractPreferences
import java.util.prefs.BackingStoreException
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The Mac's sign-in with several profiles, over the real profile host and PowerSync databases (in a temporary folder),
 * its own preferences node, and a stand-in server that answers sign-out and records who calls it.
 */
class DesktopAuthProfilesTest {
    private val prefs = Preferences.userRoot().node("io/github/bierdav/quay/test-${UUID.randomUUID()}")
    private val dbDir: File = Files.createTempDirectory("quay-auth-test").toFile()
    private val calls = Collections.synchronizedList(mutableListOf<String>())

    /** What /v1/me answers each session; the others are refused. */
    private val photos = Collections.synchronizedMap(mutableMapOf<String, String>())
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
            val me = if (exchange.requestURI.path ==
                "/v1/me"
            ) {
                photos[exchange.requestHeaders.getFirst("Authorization")]
            } else {
                null
            }
            if (me != null) {
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, me.length.toLong())
                exchange.responseBody.use { it.write(me.toByteArray()) }
            } else {
                exchange.sendResponseHeaders(status, -1)
            }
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
    fun `with several profiles it asks at start, opens only the one picked, and switches to another`() =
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

            // Picking another closes the one open; picking the one open leaves it as it is.
            auth.choose(ProfileChoice(ada.profileId, ada.name, origin))
            assertEquals(ada.profileId, assertIs<DesktopAuthState.SignedIn>(auth.state.value).store.profileId.value)
            assertFailsWith<IOException> { auth.withSignedInApi(grace.profileId) { } }
            val store = assertIs<DesktopAuthState.SignedIn>(auth.state.value).store
            auth.choose(ProfileChoice(ada.profileId, ada.name, origin))
            assertSame(store, assertIs<DesktopAuthState.SignedIn>(auth.state.value).store)
        }

    @Test
    fun `the default profile opens at startup without asking, and another can still be picked`() = runBlocking<Unit> {
        prefs.put("profiles", SavedProfiles().signedIn(ada).signedIn(grace).encode())
        auth.start()
        auth.openAtStartup(ProfileChoice(grace.profileId, grace.name, origin))
        val picker = assertIs<DesktopAuthState.ChoosingProfile>(auth.state.value)
        assertEquals(listOf(false, true), picker.profiles.map { it.default })

        val restarted = DesktopAuth(host, DatabaseDriverFactory(), prefs, dbDir)
        restarted.start()
        assertEquals("Grace", assertIs<DesktopAuthState.SignedIn>(restarted.state.value).name)
        restarted.choose(ProfileChoice(ada.profileId, ada.name, origin))
        assertEquals("Ada", assertIs<DesktopAuthState.SignedIn>(restarted.state.value).name)
        assertEquals(listOf(false, true), restarted.profiles.value.map { it.default })
    }

    @Test
    fun `signing out a profile that isn't open leaves the open one as it is`() = runBlocking<Unit> {
        prefs.put("profiles", SavedProfiles().signedIn(ada).signedIn(grace).encode())
        auth.start()
        auth.choose(ProfileChoice(ada.profileId, ada.name, origin))
        val store = assertIs<DesktopAuthState.SignedIn>(auth.state.value).store
        auth.signOut(ProfileChoice(grace.profileId, grace.name, origin))

        assertTrue(calls.any { it == "DELETE /v1/auth/session Bearer token-grace" }, "calls: $calls")
        assertTrue(calls.none { it == "DELETE /v1/auth/session Bearer token-ada" }, "calls: $calls")
        assertSame(store, assertIs<DesktopAuthState.SignedIn>(auth.state.value).store)
        assertEquals(listOf("Ada"), auth.profiles.value.map { it.name })
        assertEquals(
            listOf(ada.profileId),
            SavedProfiles.decode(prefs.get("profiles", null)).profiles.map {
                it.profileId
            },
        )
    }

    @Test
    fun `signing one profile out keeps the others, and adding one can go back to the picker`() = runBlocking<Unit> {
        prefs.put("profiles", SavedProfiles().signedIn(ada).signedIn(grace).encode())
        auth.start()
        auth.choose(ProfileChoice(ada.profileId, ada.name, origin))
        auth.signOut(ProfileChoice(ada.profileId, ada.name, origin))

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
    fun `the picker asks once for the photos it never had, and a profile's own is asked for again as it opens`() =
        runBlocking<Unit> {
            fun me(profile: SavedProfile, photo: String) =
                """{"id":"${profile.profileId}","username":"${profile.name}",""" +
                    """"avatarUrl":"$photo","avatarBlurHash":"hash"}"""
            val known = grace.copy(avatar = SavedAvatar("https://id.example/grace.png"))
            photos["Bearer token-ada"] = me(ada, "https://id.example/ada.png")
            photos["Bearer token-grace"] = me(grace, "https://id.example/grace-2.png")
            prefs.put("profiles", SavedProfiles().signedIn(ada).signedIn(known).encode())
            val keeping = launch { auth.keepAvatars() }
            suspend fun pickerWith(vararg urls: String) = withTimeout(10.seconds) {
                auth.state.first { state ->
                    state is DesktopAuthState.ChoosingProfile && state.profiles.map { it.avatarUrl } == urls.toList()
                }
            }

            auth.start()
            val picker = pickerWith("https://id.example/ada.png", "https://id.example/grace.png")
            assertEquals("hash", assertIs<DesktopAuthState.ChoosingProfile>(picker).profiles.first().avatarBlurHash)
            assertTrue(calls.none { it.endsWith("token-grace") }, "calls: $calls")

            auth.choose(ProfileChoice(grace.profileId, grace.name, origin))
            withTimeout(10.seconds) {
                while (SavedProfiles.decode(prefs.get("profiles", null)).profiles.last().avatar?.blurHash == null) {
                    delay(20)
                }
            }
            assertEquals(
                listOf("https://id.example/ada.png", "https://id.example/grace-2.png"),
                auth.profiles.value.map { it.avatarUrl },
            )
            keeping.cancel()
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

    @Test
    fun `a profile whose choice cannot be kept closes again instead of staying open behind the error`() =
        runBlocking<Unit> {
            val memory = MemoryPreferences()
            memory.put("profiles", SavedProfiles().signedIn(ada).signedIn(grace).encode())
            val auth = DesktopAuth(host, DatabaseDriverFactory(), memory, dbDir)
            auth.start()

            memory.failing = true
            auth.choose(ProfileChoice(grace.profileId, grace.name, origin))

            val picker = assertIs<DesktopAuthState.ChoosingProfile>(auth.state.value)
            assertEquals("Could not open Grace's profile.", picker.error)
            assertFailsWith<IOException> { auth.withSignedInApi(grace.profileId) { } }
        }
}

/** Preferences held in memory, whose flush fails while [failing], as a full disk would make it. */
private class MemoryPreferences : AbstractPreferences(null, "") {
    var failing = false
    private val values = mutableMapOf<String, String>()

    override fun putSpi(key: String, value: String) {
        values[key] = value
    }

    override fun getSpi(key: String): String? = values[key]

    override fun removeSpi(key: String) {
        values.remove(key)
    }

    override fun removeNodeSpi() = Unit

    override fun keysSpi(): Array<String> = values.keys.toTypedArray()

    override fun childrenNamesSpi(): Array<String> = emptyArray()

    override fun childSpi(name: String): AbstractPreferences = throw UnsupportedOperationException(name)

    override fun syncSpi() = Unit

    override fun flushSpi() {
        if (failing) throw BackingStoreException("The disk is full.")
    }
}
