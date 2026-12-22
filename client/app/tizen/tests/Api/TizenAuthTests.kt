import Quay.FakeServer.FakeQuay
import System.IO.File
import System.IO.Path
import System.IO.UnixFileMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import quay.api.generated.models.SessionInputBody
import quay.data.di.ActiveProfileHost
import quay.data.sync.QuayConnectionFactory
import quay.tizen.auth.BUILT_IN_SERVER
import quay.tizen.auth.ProfileStore
import quay.tizen.auth.ServerAddress
import quay.tizen.auth.TizenAuth
import quay.tizen.auth.TizenAuthState
import quay.ui.shared.pairing.QuayTvPairingApi
import quay.ui.shared.pairing.TvPairing
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.screens.ProfileChoice
import kotlin.time.Duration.Companion.milliseconds

private const val ALICE = "01950000-0000-7000-8000-000000000001"
private const val BOB = "01950000-0000-7000-8000-000000000002"

/** One run of the app on a TV whose data folder is [dir], built with the address [builtIn]. */
private class Tv(builtIn: String, dir: String, name: String = "Wohnzimmer") {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val host = ActiveProfileHost()
    private val runner = TvPairingRunner(scope)
    val auth = TizenAuth(host, QuayConnectionFactory(dir), ProfileStore(dir), ServerAddress(dir, builtIn), name)

    /** Shows a code until the server says that someone approved it. */
    suspend fun signInByPhone(): TizenAuthState.SignedIn {
        auth.pair(runner, auth.signedOut().server)
        return auth.state.first { it is TizenAuthState.SignedIn } as TizenAuthState.SignedIn
    }

    val actions = auth.actions(scope)

    fun profile(id: String) = auth.profiles.value.single { it.id == id }

    fun keepAvatars() = scope.launch { auth.keepAvatars() }

    suspend fun close() {
        scope.cancel()
        host.close()
    }
}

private suspend fun withTv(server: FakeQuay, dir: String, body: suspend (Tv) -> Unit) = withTv(server.Url, dir, body)

private suspend fun withTv(builtIn: String, dir: String, body: suspend (Tv) -> Unit) {
    val tv = Tv(builtIn, dir)
    try {
        body(tv)
    } finally {
        tv.close()
    }
}

private fun TizenAuth.signedIn() = state.value as? TizenAuthState.SignedIn ?: throw AssertionError("Not signed in: ${describe()}")

private fun TizenAuth.signedOut() = state.value as? TizenAuthState.SignedOut ?: throw AssertionError("Not signed out: ${describe()}")

private fun TizenAuth.choosing() = state.value as? TizenAuthState.ChoosingProfile ?: throw AssertionError("Not choosing: ${describe()}")

private fun TizenAuth.describe(): String = when (val now = state.value) {
    is TizenAuthState.SignedOut -> "signed out, server ${now.server}, error ${now.error}"
    is TizenAuthState.SignedIn -> "signed in as ${now.name}, error ${now.error}"
    is TizenAuthState.ChoosingProfile -> "choosing, error ${now.error}"
    TizenAuthState.Starting -> "starting"
}

fun tizenAuthTests() {
    test("TV: a new code follows a declined and an expired one, and an unreachable server is tried again") { _ ->
        withQuay { quay ->
            val server = quay.server
            server.FailNext("startPairing", 503)
            for (answer in listOf("denied", "expired", "approved")) server.AnswerNextPoll(answer)
            val pairing = TvPairing(QuayTvPairingApi(server.Url, "Wohnzimmer"), retryDelay = 20.milliseconds)
            val session = pairing.awaitSession()
            assertEquals("session-1", session.token)
            assertEquals(true, pairing.state.value.signingIn)
            assertEquals("ABCD-EFGH", pairing.state.value.code)
            assertEquals(4, server.RequestCount("startPairing"), "one failed, and a code for each answer")
        }
    }

    test("TV: signs in by phone, and is still signed in after a restart without the server") { dir ->
        withQuay { quay ->
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                assertEquals(false, tv.auth.signedOut().canGoBack)
                assertEquals("Alice Ö.", tv.signInByPhone().name)
                assertEquals("""{"deviceName":"Wohnzimmer"}""", quay.server.Last("startPairing", "body", ""))
                val me = tv.auth.withSignedInApi(ALICE) { it.auth.getMe().body() }
                assertEquals("alice", me.username)
                assertEquals("Bearer session-1", quay.server.Last("getMe", "headers", "Authorization"))
            }
            val file = Path.Combine(dir, "profiles.json")
            assertEquals(UnixFileMode.UserRead or UnixFileMode.UserWrite, File.GetUnixFileMode(file), "only the app reads the tokens")
            assertEquals(false, File.Exists("$file.new"))

            quay.server.Dispose()
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                assertEquals("Alice Ö.", tv.auth.signedIn().name)
                assertEquals(ALICE, tv.auth.signedIn().store.profileId.value)
            }
        }
    }

    test("TV: several profiles, each with its own session") { dir ->
        withQuay { quay ->
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                quay.server.AnswerNextPoll("approved")
                tv.signInByPhone()
                tv.auth.addProfile()
                assertEquals(true, tv.auth.signedOut().canGoBack)
                tv.auth.back()
                assertEquals(listOf("Alice Ö."), tv.auth.choosing().profiles.map { it.name })
                tv.auth.addProfile()
                quay.server.AnswerNextPoll("approved-bob")
                assertEquals("Bob", tv.signInByPhone().name)
                assertFails { tv.auth.withSignedInApi(ALICE) { it.auth.getMe() } }
            }
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                assertEquals(listOf(ALICE, BOB), tv.auth.choosing().profiles.map { it.id })
                tv.auth.choose(ProfileChoice(ALICE, "Alice Ö.", quay.server.Url))
                tv.auth.withSignedInApi(ALICE) { it.auth.getMe() }
                assertEquals("Bearer session-1", quay.server.Last("getMe", "headers", "Authorization"))

                tv.auth.choose(tv.profile(BOB))
                assertEquals("Bob", tv.auth.signedIn().name)
                assertEquals(listOf(ALICE, BOB), tv.auth.profiles.value.map { it.id })
                tv.auth.showProfiles()
                assertEquals(listOf(ALICE, BOB), tv.auth.choosing().profiles.map { it.id })
                assertFails { tv.auth.withSignedInApi(BOB) { it.auth.getMe() } }
                tv.auth.openAtStartup(tv.profile(BOB))
            }
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                assertEquals("Bob", tv.auth.signedIn().name, "the default profile opens without asking")
                assertEquals(listOf(false, true), tv.auth.profiles.value.map { it.default })

                // One that isn't open, as the settings do it.
                tv.actions.signOut(tv.profile(ALICE))
                withTimeout(10_000) { tv.auth.profiles.first { it.size == 1 } }
                assertEquals("Bearer session-1", quay.server.Last("revokeSession", "headers", "Authorization"))
                assertEquals("Bob", tv.auth.signedIn().name)
                assertEquals(null, tv.auth.signedIn().error)
                tv.auth.signOut(tv.profile(BOB))
                assertEquals(false, tv.auth.signedOut().canGoBack)
            }
        }
    }

    test("TV: keeps the profiles' photos for the picker") { dir ->
        withQuay { quay ->
            withTv(quay.server, dir) { tv ->
                val store = ProfileStore(dir)
                tv.auth.start()
                quay.server.AnswerNextPoll("approved")
                tv.signInByPhone()
                assertEquals(null, store.load().profiles.single().avatar?.url)
                tv.keepAvatars()
                withTimeout(10_000) { while (store.load().profiles.single().avatar?.url == null) delay(20) }

                // As a version without photos kept it.
                val kept = store.load()
                store.save(kept.copy(profiles = kept.profiles.map { it.copy(avatar = null) }))
                tv.auth.addProfile()
                tv.auth.back()
                val shown = withTimeout(10_000) {
                    tv.auth.state.first { it is TizenAuthState.ChoosingProfile && it.profiles.single().avatarUrl != null }
                } as TizenAuthState.ChoosingProfile
                assertEquals("https://photos.example.com/alice.jpg", shown.profiles.single().avatarUrl)
                assertEquals("LEHV6nWB2yk8pyo0adR*.7kCMdnj", shown.profiles.single().avatarBlurHash)
                assertEquals("session-1", store.load().profiles.single().token)
            }
        }
    }

    test("TV: signing out needs the server, unless the session has ended") { dir ->
        withQuay { quay ->
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                quay.server.AnswerNextPoll("approved")
                tv.signInByPhone()
                quay.server.FailNext("revokeSession", 503)
                tv.auth.signOut(tv.profile(ALICE))
                assertEquals("Could not sign out. Try again when online.", tv.auth.signedIn().error)
                assertEquals(1, ProfileStore(dir).load().profiles.size)

                quay.server.ExpireSessions()
                tv.auth.signOut(tv.profile(ALICE))
                assertEquals(null, tv.auth.signedOut().error)
                assertEquals(0, ProfileStore(dir).load().profiles.size)
            }
        }
    }

    test("TV: without a server address it asks for one, and keeps it") { dir ->
        withTv("", dir) { tv ->
            tv.auth.start()
            assertEquals("", tv.auth.signedOut().server)
            assertEquals(true, tv.auth.signedOut().askServer)
            assertEquals(false, tv.auth.signedOut().canGoBack, "there is nothing to go back to")

            for (wrong in listOf(
                "", "https://", "quay.example.com", "http://quay.example.com", "https://quay.example.com/films",
                "https://me@quay.example.com", "https://quay.example.com?a=b", "https://quay.example.com/#a", "https://a b",
            )) {
                tv.auth.useServer(wrong)
                assertEquals("Enter a valid HTTPS server address.", tv.auth.signedOut().error, wrong)
                assertEquals(wrong, tv.auth.signedOut().server, "stays in the field to correct")
                assertEquals(true, tv.auth.signedOut().askServer)
            }
            tv.auth.useServer(" https://quay.example.com:8443/ ")
            assertEquals("https://quay.example.com:8443", tv.auth.signedOut().server)
            assertEquals(null, tv.auth.signedOut().error)
            assertEquals(false, tv.auth.signedOut().askServer)
        }
        withTv("https://built-in.example.com", dir) { tv ->
            tv.auth.start()
            assertEquals("https://quay.example.com:8443", tv.auth.signedOut().server, "the saved address replaces the built-in one")
            tv.auth.changeServer()
            assertEquals("https://quay.example.com:8443", tv.auth.signedOut().server)
            assertEquals(true, tv.auth.signedOut().askServer)
            assertEquals(true, tv.auth.signedOut().canGoBack)
            tv.auth.useServer("nonsense")
            tv.auth.back()
            assertEquals("https://quay.example.com:8443", tv.auth.signedOut().server)
            assertEquals(false, tv.auth.signedOut().askServer)
            assertEquals(false, tv.auth.signedOut().canGoBack)
        }
    }

    test("TV: each profile stays on its own server when the address changes") { dir ->
        withQuay { first ->
            withQuay { second ->
                withTv(first.server, dir) { tv ->
                    tv.auth.start()
                    first.server.AnswerNextPoll("approved")
                    assertEquals(first.server.Url, tv.signInByPhone().server)
                }
                // Typing it would need HTTPS, which the fake servers don't have.
                ServerAddress(dir).save(second.server.Url)
                withTv(first.server, dir) { tv ->
                    tv.auth.start()
                    assertEquals(first.server.Url, tv.auth.signedIn().server)
                    tv.auth.addProfile()
                    assertEquals(second.server.Url, tv.auth.signedOut().server)
                    second.server.AnswerNextPoll("approved-bob")
                    assertEquals(second.server.Url, tv.signInByPhone().server)
                    tv.auth.withSignedInApi(BOB) { it.auth.getMe() }
                    assertEquals(1, second.server.RequestCount("getMe"))

                    tv.auth.choose(tv.profile(ALICE))
                    val asked = first.server.RequestCount("getMe")
                    tv.auth.withSignedInApi(ALICE) { it.auth.getMe() }
                    assertEquals(asked + 1, first.server.RequestCount("getMe"))
                    assertEquals(1, second.server.RequestCount("getMe"))
                }
            }
        }
    }

    test("TV: an approval for a server that is being changed doesn't count") { dir ->
        withQuay { quay ->
            quay.signIn()
            val session = quay.client.auth.exchangeLoginCode(SessionInputBody(code = "c".repeat(43), codeVerifier = "v".repeat(43))).body()
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                tv.auth.changeServer()
                assertEquals(false, tv.auth.signInPaired(quay.server.Url, session))
                tv.auth.back()
                assertEquals(false, tv.auth.signInPaired("https://other.example.com", session))
                assertEquals(true, tv.auth.signInPaired(quay.server.Url, session))
            }
        }
    }

    test("TV: a name the server would refuse is cut, and an empty one replaced") { dir ->
        withQuay { quay ->
            for ((name, sent) in listOf(" " + "W".repeat(61) to "W".repeat(60), " " to "Samsung TV")) {
                val tv = Tv(quay.server.Url, dir, name)
                tv.auth.start()
                tv.signInByPhone()
                assertEquals("{\"deviceName\":\"$sent\"}", quay.server.Last("startPairing", "body", ""))
                tv.auth.signOut(tv.profile(ALICE))
                tv.close()
            }
        }
    }

    test("TV: the app has the address that quayServerUrl gave its build") { _ ->
        assertEquals(System.Environment.GetEnvironmentVariable("quayServerUrl") ?: "", BUILT_IN_SERVER)
    }

    test("TV: an unreadable profile file means signing in again") { dir ->
        withQuay { quay ->
            File.WriteAllText(Path.Combine(dir, "profiles.json"), """{"profiles":[{"serv""")
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                assertEquals(null, tv.auth.signedOut().error)
            }
        }
    }
}
