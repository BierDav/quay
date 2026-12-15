package quay.desktop

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import com.powersync.DatabaseDriverFactory
import com.powersync.connectors.PowerSyncCredentials
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import quay.api.QuayApiClient
import quay.api.generated.models.IntroInterval
import quay.api.generated.models.PlaybackOutputBody
import quay.api.generated.models.SessionInputBody
import quay.data.di.ActiveProfileHost
import quay.data.di.QuaySessionConfig
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import java.awt.Desktop
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.prefs.Preferences

internal sealed interface DesktopAuthState {
    data object Starting : DesktopAuthState
    data class SignedOut(val server: String, val error: String? = null, val waitingForBrowser: Boolean = false) :
        DesktopAuthState
    data class SignedIn(val name: String, val server: String, val store: ProfileSyncStore, val error: String? = null) :
        DesktopAuthState
}

private data class DesktopSession(val server: String, val profile: String, val name: String, val token: String)

internal class DesktopAuth(private val host: ActiveProfileHost, private val driver: DatabaseDriverFactory) {
    private val mutex = Mutex()
    private val prefs = Preferences.userRoot().node("io/github/bierdav/quay/desktop")
    private val mutableState = MutableStateFlow<DesktopAuthState>(DesktopAuthState.Starting)
    val state = mutableState.asStateFlow()
    private var currentSession: DesktopSession? = null
    private var activeCallbackServer: HttpServer? = null

    suspend fun start() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (mutableState.value != DesktopAuthState.Starting) return@withLock
            val session = loadSession()
            if (session == null) {
                host.openLocal(driver, options = storeOptions())
                mutableState.value = DesktopAuthState.SignedOut(defaultServer())
            } else {
                mutableState.value =
                    recover(DesktopAuthState.SignedOut(session.server, "Could not open your profile.")) {
                        connect(session)
                    }
            }
        }
    }

    suspend fun signInWithBrowser(serverInput: String) = withContext(Dispatchers.IO) {
        val server = httpsOrigin(serverInput)
        if (server == null) {
            mutableState.value = DesktopAuthState.SignedOut(serverInput, "Enter a valid HTTPS server address.")
            return@withContext
        }
        activeCallbackServer?.stop(0)
        val callbackResult = CompletableDeferred<Map<String, String>>()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = http.address.port
        val redirectUri = "http://127.0.0.1:$port/auth"
        http.createContext("/auth") { exchange ->
            val params = parseQuery(exchange.requestURI.rawQuery.orEmpty())
            val html = "<html><body style='font-family:system-ui;background:#111;color:#fff;padding:40px'>" +
                "<h2>Signed in to Quay</h2><p>You can close this tab and return to Quay.</p></body></html>"
            val bytes = html.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            callbackResult.complete(params)
        }
        http.start()
        activeCallbackServer = http

        val verifier = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        val loginUrl = "$server/auth/login?redirect_uri=${URLEncoder.encode(redirectUri, Charsets.UTF_8)}" +
            "&code_challenge=${URLEncoder.encode(challenge, Charsets.UTF_8)}"

        mutableState.value = DesktopAuthState.SignedOut(server, waitingForBrowser = true)
        runCatching {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(URI(loginUrl))
            }
        }.onFailure {
            http.stop(0)
            activeCallbackServer = null
            mutableState.value = DesktopAuthState.SignedOut(server, "Could not open browser.")
            return@withContext
        }

        try {
            val params = callbackResult.await()
            if (params["error"] == "access_denied") {
                mutableState.value = DesktopAuthState.SignedOut(server, "This account does not have access to Quay.")
                return@withContext
            }
            val code = params["code"]
            if (code.isNullOrBlank()) {
                mutableState.value = DesktopAuthState.SignedOut(server, "Sign-in was cancelled.")
                return@withContext
            }
            mutableState.value = DesktopAuthState.Starting
            mutex.withLock {
                mutableState.value = recover(DesktopAuthState.SignedOut(server, "Sign-in failed. Try again.")) {
                    val session = exchange(server, code, verifier)
                    saveSession(session)
                    connect(session)
                }
            }
        } finally {
            http.stop(0)
            if (activeCallbackServer === http) activeCallbackServer = null
        }
    }

    suspend fun signOut() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val active = mutableState.value as? DesktopAuthState.SignedIn ?: return@withLock
            val session = currentSession ?: return@withLock
            mutableState.value = recover(active.copy(error = "Could not sign out.")) {
                withApi(session.server, session.token) { client ->
                    val response = client.auth.revokeSession()
                    if (!response.success && response.status != 401) throw IOException("Session revocation failed")
                }
                prefs.remove(KEY_PROFILE)
                prefs.remove(KEY_NAME)
                prefs.remove(KEY_TOKEN)
                prefs.flush()
                host.signOut(driver, localOptions = storeOptions())
                currentSession = null
                DesktopAuthState.SignedOut(session.server)
            }
        }
    }

    suspend fun startPlayback(videoId: String): PlaybackOutputBody = withSignedInApi { client ->
        val response = client.videos.startPlayback(videoId)
        if (!response.success) throw IOException("Could not start playback.")
        response.body()
    }

    suspend fun setIntro(videoId: String, interval: IntroInterval?) = withSignedInApi { client ->
        val response = if (interval == null) {
            client.videos.deleteVideoIntro(videoId)
        } else {
            client.videos.putVideoIntro(videoId, interval)
        }
        if (!response.success) throw IOException("Could not save the intro marker.")
    }

    suspend fun <T> withSignedInApi(block: suspend (QuayApiClient) -> T): T = withContext(Dispatchers.IO) {
        val session = mutex.withLock { currentSession } ?: throw IOException("Not signed in.")
        withApi(session.server, session.token, block)
    }

    private suspend fun connect(session: DesktopSession): DesktopAuthState.SignedIn {
        val store = host.connectSession(
            driver,
            QuaySessionConfig(
                serverBaseUrl = session.server,
                profileId = ProfileId(session.profile),
                accessTokenProvider = { session.token },
                syncEndpointProvider = {
                    withApi(session.server, session.token) { client ->
                        val response = client.auth.issueSyncToken()
                        if (!response.success) throw IOException("Sync token request failed (${response.status})")
                        val body = response.body()
                        PowerSyncCredentials(endpoint = body.endpoint, token = body.token)
                    }
                },
                storeOptions = storeOptions(),
            ),
        )
        currentSession = session
        return DesktopAuthState.SignedIn(session.name, session.server, store)
    }

    private fun storeOptions(): ProfileSyncStoreOptions {
        val dir = File(System.getProperty("user.home"), "Library/Application Support/Quay/db")
        dir.mkdirs()
        return ProfileSyncStoreOptions(dbDirectory = dir.absolutePath)
    }

    private suspend fun exchange(server: String, code: String, verifier: String): DesktopSession =
        withApi(server, token = null) { client ->
            val response = client.auth.exchangeLoginCode(SessionInputBody(code = code, codeVerifier = verifier))
            if (!response.success) throw IOException("Sign-in exchange failed (${response.status})")
            val body = response.body()
            DesktopSession(
                server = server,
                profile = body.profile.id,
                name = body.profile.displayName ?: body.profile.username,
                token = body.token,
            )
        }

    private suspend fun <T> withApi(server: String, token: String?, block: suspend (QuayApiClient) -> T): T {
        val client = QuayApiClient(server, { token })
        return try {
            block(client)
        } finally {
            client.close()
        }
    }

    private fun loadSession(): DesktopSession? {
        val parts = listOfNotNull(
            prefs.get(KEY_SERVER, null),
            prefs.get(KEY_PROFILE, null),
            prefs.get(KEY_NAME, null),
            prefs.get(KEY_TOKEN, null),
        )
        return if (parts.size == 4) DesktopSession(parts[0], parts[1], parts[2], parts[3]) else null
    }

    private fun saveSession(session: DesktopSession) {
        prefs.put(KEY_SERVER, session.server)
        prefs.put(KEY_PROFILE, session.profile)
        prefs.put(KEY_NAME, session.name)
        prefs.put(KEY_TOKEN, session.token)
        prefs.flush()
    }

    private fun defaultServer(): String = prefs.get(KEY_SERVER, null).orEmpty().ifBlank { "https://quay.quickme.at" }

    private suspend fun recover(fallback: DesktopAuthState, block: suspend () -> DesktopAuthState): DesktopAuthState =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            fallback
        }

    private fun httpsOrigin(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        val candidate = if ("://" in trimmed) trimmed else "https://$trimmed"
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host.isNullOrBlank()) return null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "https://${uri.host}$port"
    }

    private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun parseQuery(query: String): Map<String, String> = query.split('&')
        .mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) {
                null
            } else {
                URLDecoder.decode(part.substring(0, idx), Charsets.UTF_8) to
                    URLDecoder.decode(part.substring(idx + 1), Charsets.UTF_8)
            }
        }
        .toMap()

    private companion object {
        const val KEY_SERVER = "server"
        const val KEY_PROFILE = "profile"
        const val KEY_NAME = "name"
        const val KEY_TOKEN = "token"
    }
}
