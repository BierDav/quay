package quay.desktop

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import com.powersync.DatabaseDriverFactory
import com.powersync.connectors.PowerSyncCredentials
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import quay.api.QuayApiClient
import quay.api.generated.models.IntroInterval
import quay.api.generated.models.PlaybackOutputBody
import quay.api.generated.models.SessionInputBody
import quay.data.di.ActiveProfileHost
import quay.data.di.QuaySessionConfig
import quay.data.download.StreamUrl
import quay.data.model.ProfileId
import quay.data.profiles.SavedProfile
import quay.data.profiles.SavedProfiles
import quay.data.profiles.refreshAvatars
import quay.data.profiles.savedAvatar
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.toChoices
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

    /** Several profiles are signed in on this Mac: whoever uses it picks theirs, or adds another. */
    data class ChoosingProfile(val profiles: List<ProfileChoice>, val error: String? = null) : DesktopAuthState

    /** [canGoBack]: other profiles are signed in here, so signing in adds one and may be left for them. */
    data class SignedOut(
        val server: String,
        val error: String? = null,
        val waitingForBrowser: Boolean = false,
        val canGoBack: Boolean = false,
    ) : DesktopAuthState
    data class SignedIn(val name: String, val server: String, val store: ProfileSyncStore, val error: String? = null) :
        DesktopAuthState
}

/**
 * The Mac's sign-in: the profiles signed in on it, each with the session its own sign-in gave it, and the one open
 * now. With several and no default among them, it asks at every start which one to open. Only the one open reaches the
 * server, with its own token, so one profile never sees another's data.
 */
internal class DesktopAuth(
    private val host: ActiveProfileHost,
    private val driver: DatabaseDriverFactory,
    private val prefs: Preferences = Preferences.userRoot().node("io/github/bierdav/quay/desktop"),
    private val dbDirectory: File = File(System.getProperty("user.home"), "Library/Application Support/Quay/db"),
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<DesktopAuthState>(DesktopAuthState.Starting)
    val state = mutableState.asStateFlow()
    private val mutableProfiles = MutableStateFlow<List<ProfileChoice>>(emptyList())

    /** The profiles signed in here, the open one among them. */
    val profiles = mutableProfiles.asStateFlow()
    private var currentSession: SavedProfile? = null
    private var activeCallbackServer: HttpServer? = null

    /** The browser sign-in waiting for its answer; [back] gives it up. */
    private var pendingCallback: CompletableDeferred<Map<String, String>>? = null

    suspend fun start() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (mutableState.value != DesktopAuthState.Starting) return@withLock
            val profiles = loadProfiles()
            mutableProfiles.value = profiles.toChoices()
            val only = profiles.atStartup()
            mutableState.value = when {
                only != null -> recover(notOpened(profiles, only)) {
                    connect(only)
                }

                profiles.profiles.isNotEmpty() -> {
                    host.openLocal(driver, options = storeOptions())
                    choosing(profiles)
                }

                else -> {
                    host.openLocal(driver, options = storeOptions())
                    DesktopAuthState.SignedOut(defaultServer())
                }
            }
        }
    }

    /**
     * Keeps the photos the picker shows, for as long as it runs: the open profile's is asked for each time it opens,
     * and on the picker only those never asked for, so a profile that isn't open stays quiet otherwise.
     */
    suspend fun keepAvatars() = withContext(Dispatchers.IO) {
        state.map {
            when (it) {
                is DesktopAuthState.ChoosingProfile -> it::class
                is DesktopAuthState.SignedIn -> it.store
                else -> null
            }
        }.distinctUntilChanged().collectLatest { showing ->
            if (showing == null) return@collectLatest
            val profiles = mutex.withLock {
                currentSession?.let(::listOf) ?: loadProfiles().profiles.filter { it.avatar == null }
            }
            refreshAvatars(profiles, ask = { profile, block ->
                withApi(profile.server, profile.token, block)
            }) { profile, avatar ->
                mutex.withLock {
                    val kept = loadProfiles().withAvatar(profile, avatar)
                    saveProfiles(kept)
                    val picker = mutableState.value as? DesktopAuthState.ChoosingProfile
                    if (picker != null) mutableState.value = choosing(kept, picker.error)
                }
            }
        }
    }

    /** What the screens do with the profiles signed in here, each in [scope]. */
    fun actions(scope: CoroutineScope) = object : ProfileActions {
        override fun pick(profile: ProfileChoice) {
            scope.launch { choose(profile) }
        }

        override fun add() {
            scope.launch { addProfile() }
        }

        override fun setDefault(profile: ProfileChoice?) {
            scope.launch { openAtStartup(profile) }
        }

        override fun signOut(profile: ProfileChoice) {
            scope.launch { this@DesktopAuth.signOut(profile) }
        }
    }

    /** Whether a profile is open or being picked, rather than one opening or signing in just now. */
    private fun canLeaveProfile() =
        mutableState.value is DesktopAuthState.ChoosingProfile || mutableState.value is DesktopAuthState.SignedIn

    /** Opens [choice], one of the profiles signed in here, with its own session, closing the one open. */
    suspend fun choose(choice: ProfileChoice) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!canLeaveProfile()) return@withLock
            val profiles = loadProfiles()
            val profile = profiles.find(choice.server, choice.id) ?: return@withLock
            if (currentSession?.sameAs(profile) == true) return@withLock
            mutableState.value = DesktopAuthState.Starting
            mutableState.value = recover(choosing(profiles, "Could not open ${profile.name}'s profile.")) {
                closeProfile()
                openKept(profile, profiles.using(profile))
            }
        }
    }

    /** Opens [choice] at startup from now on, without asking who is watching; null asks again. */
    suspend fun openAtStartup(choice: ProfileChoice?) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val profiles = loadProfiles()
            val kept = profiles.withDefault(choice?.let { profiles.find(it.server, it.id) })
            // Not kept, it shows as it was.
            if (runCatching { saveProfiles(kept) }.isFailure) return@withLock
            val picker = mutableState.value as? DesktopAuthState.ChoosingProfile
            if (picker != null) mutableState.value = choosing(kept, picker.error)
        }
    }

    /** Signs in another profile, beside those signed in here; the one open closes for it. */
    suspend fun addProfile() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!canLeaveProfile()) return@withLock
            closeProfile()
            mutableState.value = DesktopAuthState.SignedOut(defaultServer(), canGoBack = true)
        }
    }

    /** Leaves signing in another profile for the profiles signed in here, giving up a browser sign-in under way. */
    suspend fun back() = mutex.withLock {
        val signedOut = mutableState.value as? DesktopAuthState.SignedOut ?: return@withLock
        if (!signedOut.canGoBack) return@withLock
        // Under the lock, so a browser callback that arrived just before is either taken whole or dropped.
        pendingCallback?.cancel()
        pendingCallback = null
        activeCallbackServer?.stop(0)
        activeCallbackServer = null
        mutableState.value = choosing(loadProfiles())
    }

    suspend fun signInWithBrowser(serverInput: String) = withContext(Dispatchers.IO) {
        val canGoBack = loadProfiles().profiles.isNotEmpty()
        val callbackResult = CompletableDeferred<Map<String, String>>()
        val (server, http) = mutex.withLock {
            // Back went to the profiles while this sign-in was starting.
            if (mutableState.value !is DesktopAuthState.SignedOut) return@withLock null
            val server = httpsOrigin(serverInput)
            if (server == null) {
                mutableState.value =
                    DesktopAuthState.SignedOut(
                        serverInput,
                        "Enter a valid HTTPS server address.",
                        canGoBack = canGoBack,
                    )
                return@withLock null
            }
            activeCallbackServer?.stop(0)
            pendingCallback?.cancel()
            pendingCallback = callbackResult
            val http = callbackServer(callbackResult)
            activeCallbackServer = http
            mutableState.value = DesktopAuthState.SignedOut(server, waitingForBrowser = true, canGoBack = canGoBack)
            server to http
        } ?: return@withContext
        val redirectUri = "http://127.0.0.1:${http.address.port}/auth"

        val verifier = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        // Adding a profile asks the identity provider to sign in afresh, not to reuse the account it remembers.
        val loginUrl = "$server/auth/login?redirect_uri=${URLEncoder.encode(redirectUri, Charsets.UTF_8)}" +
            "&code_challenge=${URLEncoder.encode(challenge, Charsets.UTF_8)}" +
            if (canGoBack) "&prompt=login" else ""

        try {
            val opened = runCatching {
                if (Desktop.isDesktopSupported()) {
                    Desktop.getDesktop().browse(URI(loginUrl))
                }
            }.isSuccess
            val params = if (opened) callbackResult.await() else null
            mutex.withLock {
                // Back, or a newer sign-in, gave this one up while its callback was on the way.
                if (pendingCallback !== callbackResult) return@withLock
                mutableState.value = finishSignIn(server, canGoBack, params, verifier)
            }
        } finally {
            // Under the lock too, so this attempt never clears a newer one's server or callback.
            withContext(NonCancellable) {
                mutex.withLock {
                    http.stop(0)
                    if (activeCallbackServer === http) activeCallbackServer = null
                    if (pendingCallback === callbackResult) pendingCallback = null
                }
            }
        }
    }

    /** What signing in comes to once the browser has come back with [params], or null when it never opened. */
    private suspend fun finishSignIn(
        server: String,
        canGoBack: Boolean,
        params: Map<String, String>?,
        verifier: String,
    ): DesktopAuthState {
        val code = params?.get("code")
        return when {
            params == null -> DesktopAuthState.SignedOut(server, "Could not open browser.", canGoBack = canGoBack)

            params["error"] == "access_denied" -> DesktopAuthState.SignedOut(
                server,
                "This account does not have access to Quay.",
                canGoBack = canGoBack,
            )

            code.isNullOrBlank() -> DesktopAuthState.SignedOut(server, "Sign-in was cancelled.", canGoBack = canGoBack)

            else -> {
                mutableState.value = DesktopAuthState.Starting
                recover(DesktopAuthState.SignedOut(server, "Sign-in failed. Try again.", canGoBack = canGoBack)) {
                    val session = exchange(server, code, verifier)
                    // Another profile open meanwhile closes first: only one profile is open at a time.
                    closeProfile()
                    openKept(session, loadProfiles().signedIn(session))
                }
            }
        }
    }

    /** The local page the browser comes back to, handing its query to [result]. */
    private fun callbackServer(result: CompletableDeferred<Map<String, String>>): HttpServer {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/auth") { exchange ->
            val params = parseQuery(exchange.requestURI.rawQuery.orEmpty())
            val bytes = callbackPage(params).toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            result.complete(params)
        }
        http.start()
        return http
    }

    /** Signs [choice] out of this Mac, open or not; the other profiles signed in here stay. */
    suspend fun signOut(choice: ProfileChoice) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val before = mutableState.value
            val profiles = loadProfiles()
            val session = profiles.find(choice.server, choice.id) ?: return@withLock
            val open = currentSession?.sameAs(session) == true
            val failed = when (before) {
                is DesktopAuthState.SignedIn -> before.copy(error = "Could not sign out. Try again when online.")
                is DesktopAuthState.ChoosingProfile -> before.copy(error = "Could not sign out. Try again when online.")
                else -> return@withLock
            }
            mutableState.value = recover(failed) {
                withApi(session.server, session.token) { client ->
                    val response = client.auth.revokeSession()
                    if (!response.success && response.status != 401) throw IOException("Session revocation failed")
                }
                val left = profiles.signedOut(session)
                saveProfiles(left)
                if (open) closeProfile()
                when {
                    !open && before is DesktopAuthState.SignedIn -> before.copy(error = null)
                    left.profiles.isEmpty() -> DesktopAuthState.SignedOut(session.server)
                    else -> choosing(left)
                }
            }
        }
    }

    suspend fun startPlayback(videoId: String, profile: String): PlaybackOutputBody =
        withSignedInApi(profile) { client ->
            val response = client.videos.startPlayback(videoId)
            if (!response.success) throw IOException("Could not start playback.")
            response.body()
        }

    suspend fun setIntro(videoId: String, interval: IntroInterval?, profile: String) =
        withSignedInApi(profile) { client ->
            val response = if (interval == null) {
                client.videos.deleteVideoIntro(videoId)
            } else {
                client.videos.putVideoIntro(videoId, interval)
            }
            if (!response.success) throw IOException("Could not save the intro marker.")
        }

    /**
     * The stream URL of [videoId] for this Mac's downloads, which belong to the Mac rather than a profile: as the
     * profile open now asks for it.
     */
    suspend fun downloadStreamUrl(videoId: String): StreamUrl = withContext(Dispatchers.IO) {
        val session = mutex.withLock { currentSession } ?: throw IOException("Not signed in.")
        val playback = startPlayback(videoId, session.profileId)
        // Only a ready package is downloaded, never one still being made.
        check(playback.live != true) { "This video is still being packaged" }
        StreamUrl(playback.streamUrl, playback.packageId)
    }

    /**
     * Calls the server as [profile], which must be the profile open now: whatever another profile left running gets
     * no answer with this one's session.
     */
    suspend fun <T> withSignedInApi(profile: String, block: suspend (QuayApiClient) -> T): T =
        withContext(Dispatchers.IO) {
            val session = mutex.withLock { currentSession } ?: throw IOException("Not signed in.")
            if (session.profileId != profile) throw IOException("Another profile is open now.")
            withApi(session.server, session.token, block)
        }

    /** What shows when [only] couldn't open at startup: the picker, if there are others to open instead. */
    private fun notOpened(profiles: SavedProfiles, only: SavedProfile): DesktopAuthState = if (profiles.profiles.size >
        1
    ) {
        choosing(profiles, "Could not open ${only.name}'s profile.")
    } else {
        DesktopAuthState.SignedOut(only.server, "Could not open your profile.")
    }

    /** The profiles signed in here, as the picker shows them, and [error] if opening one failed. */
    private fun choosing(profiles: SavedProfiles, error: String? = null) = DesktopAuthState.ChoosingProfile(
        profiles.toChoices(),
        error,
    )

    /** Closes the open profile's store and session, if any, for a local one that holds nothing of it. */
    private suspend fun closeProfile() {
        if (currentSession == null) return
        currentSession = null
        host.signOut(driver, localOptions = storeOptions(), clearPersistedSession = false)
    }

    /**
     * Opens [session] and keeps [profiles]; when keeping them fails, the profile closes again, so what shows as
     * failed is not open behind it.
     */
    private suspend fun openKept(session: SavedProfile, profiles: SavedProfiles): DesktopAuthState.SignedIn {
        val signedIn = connect(session)
        runCatching { saveProfiles(profiles) }.onFailure {
            closeProfile()
            throw it
        }
        return signedIn
    }

    private suspend fun connect(session: SavedProfile): DesktopAuthState.SignedIn {
        val store = host.connectSession(
            driver,
            QuaySessionConfig(
                serverBaseUrl = session.server,
                profileId = ProfileId(session.profileId),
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
        dbDirectory.mkdirs()
        return ProfileSyncStoreOptions(dbDirectory = dbDirectory.absolutePath)
    }

    private suspend fun exchange(server: String, code: String, verifier: String): SavedProfile =
        withApi(server, token = null) { client ->
            val response = client.auth.exchangeLoginCode(SessionInputBody(code = code, codeVerifier = verifier))
            if (!response.success) throw IOException("Sign-in exchange failed (${response.status})")
            val body = response.body()
            SavedProfile(
                server = server,
                profileId = body.profile.id,
                name = body.profile.displayName ?: body.profile.username,
                token = body.token,
                avatar = body.profile.savedAvatar(),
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

    /** The profiles signed in here; the one session kept before there could be several becomes the first. */
    private fun loadProfiles(): SavedProfiles {
        prefs.get(KEY_PROFILES, null)?.let { return SavedProfiles.decode(it) }
        val parts = listOfNotNull(
            prefs.get(KEY_SERVER, null),
            prefs.get(KEY_PROFILE, null),
            prefs.get(KEY_NAME, null),
            prefs.get(KEY_TOKEN, null),
        )
        if (parts.size != 4) return SavedProfiles()
        val kept = SavedProfiles().signedIn(SavedProfile(parts[0], parts[1], parts[2], parts[3]))
        saveProfiles(kept)
        return kept
    }

    private fun saveProfiles(profiles: SavedProfiles) {
        prefs.put(KEY_PROFILES, profiles.encode())
        profiles.profiles.lastOrNull()?.let { prefs.put(KEY_SERVER, it.server) }
        // The single session kept before goes: from now on the list is all there is.
        prefs.remove(KEY_PROFILE)
        prefs.remove(KEY_NAME)
        prefs.remove(KEY_TOKEN)
        prefs.flush()
        mutableProfiles.value = profiles.toChoices()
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
        const val KEY_PROFILES = "profiles"
    }
}

/** The page the browser shows when it comes back to the Mac with [params]: what became of signing in. */
internal fun callbackPage(params: Map<String, String>): String {
    val (title, body) = when {
        params["error"] == "access_denied" ->
            "Quay couldn’t sign you in" to "This account does not have access to Quay. You can close this tab."

        params["code"].isNullOrBlank() -> "Sign-in was cancelled" to "You can close this tab and return to Quay."

        else -> "Signed in to Quay" to "You can close this tab and return to Quay."
    }
    return "<html><body style='font-family:system-ui;background:#111;color:#fff;padding:40px'>" +
        "<h2>$title</h2><p>$body</p></body></html>"
}
