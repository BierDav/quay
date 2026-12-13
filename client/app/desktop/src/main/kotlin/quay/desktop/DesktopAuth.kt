package quay.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.powersync.DatabaseDriverFactory
import com.powersync.connectors.PowerSyncCredentials
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import quay.api.QuayApiClient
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
        val server = prefs.get(KEY_SERVER, null) ?: return null
        val profile = prefs.get(KEY_PROFILE, null) ?: return null
        val name = prefs.get(KEY_NAME, null) ?: return null
        val token = prefs.get(KEY_TOKEN, null) ?: return null
        return DesktopSession(server, profile, name, token)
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

@Composable
internal fun DesktopSignInScreen(state: DesktopAuthState.SignedOut, onSignIn: (String) -> Unit) {
    var server by remember(state.server) { mutableStateOf(state.server) }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.widthIn(max = 420.dp).padding(24.dp),
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 2.dp,
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "Sign in to Quay",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Connect to your Quay server to sync your library, watch progress, and recommendations.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = server,
                    onValueChange = { server = it },
                    label = { Text("Server URL") },
                    singleLine = true,
                    enabled = !state.waitingForBrowser,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (state.error != null) {
                    Text(
                        text = state.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Button(
                    onClick = { onSignIn(server) },
                    enabled = !state.waitingForBrowser && server.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    if (state.waitingForBrowser) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Text("Waiting for browser sign-in…")
                        }
                    } else {
                        Text("Sign in with browser")
                    }
                }
            }
        }
    }
}

@Composable
internal fun DesktopAccountScreen(auth: DesktopAuthState.SignedIn, onSignOut: () -> Unit) {
    val scope = rememberCoroutineScope()
    val pauseOnMetered by DesktopDownloads.pauseOnMetered.collectAsStateWithLifecycle()
    Column(
        modifier = Modifier.fillMaxSize().padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text = "Account", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(text = auth.name, style = MaterialTheme.typography.titleMedium)
        Text(
            text = auth.server,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(text = "Downloads", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Row(
            modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
                Text(text = "Pause downloads on metered network", style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = "Pause offline downloads when on a hotspot or cellular connection.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = pauseOnMetered,
                onCheckedChange = { DesktopDownloads.setPauseOnMetered(it) },
            )
        }
        if (auth.error != null) {
            Text(text = auth.error, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = { scope.launch { onSignOut() } }) {
            Text("Sign out")
        }
    }
}
