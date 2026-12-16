package quay.web

import com.powersync.connectors.PowerSyncCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import quay.api.QuayApiClient
import quay.api.generated.models.PlaybackOutputBody
import quay.api.generated.models.SessionInputBody
import quay.data.di.ActiveProfileHost
import quay.data.di.QuaySessionConfig
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.QuayConnectionFactory

internal sealed interface WebAuthState {
    data object Starting : WebAuthState
    data class SignedOut(val error: String? = null) : WebAuthState
    data class SignedIn(val name: String, val store: ProfileSyncStore, val error: String? = null) : WebAuthState
}

private data class WebSession(val profile: String, val name: String, val token: String)

/** Thrown when a Quay API call made on behalf of the browser session fails. */
internal class WebApiException(message: String) : IllegalStateException(message)

/**
 * Signs in to the Quay server this page was loaded from, through the same quickme.at OpenID Connect flow as the
 * apps: `/auth/login` sends the browser to the identity provider, which returns to this page with a one-time code
 * that is exchanged (with the PKCE verifier kept in `sessionStorage`) for a Quay session token kept in
 * `localStorage`. In the Samsung TV app the identity provider shows in a window of its own instead, which hands the
 * code back to this page ([openSignInWindow]).
 */
internal class WebAuth(
    private val host: ActiveProfileHost,
    private val connections: QuayConnectionFactory,
    val server: String,
    private val scope: CoroutineScope,
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<WebAuthState>(WebAuthState.Starting)
    val state = mutableState.asStateFlow()
    private var currentSession: WebSession? = null

    suspend fun start() = mutex.withLock {
        if (mutableState.value != WebAuthState.Starting) return@withLock
        val code = queryParameter("code")
        val error = queryParameter("error")
        if (code != null || error != null) clearQuery()
        val verifier = takeVerifier()
        mutableState.value = signedInWith(code, error, verifier)
            ?: loadSession()?.let { session ->
                recover(WebAuthState.SignedOut("Could not open your profile.")) { connect(session) }
            }
            ?: WebAuthState.SignedOut()
    }

    /** The state the identity provider's answer leads to; null when there is no answer to act on. */
    private suspend fun signedInWith(code: String?, error: String?, verifier: String?): WebAuthState? = when {
        error == "access_denied" -> WebAuthState.SignedOut("This account does not have access to Quay.")

        error != null -> WebAuthState.SignedOut("Sign-in was cancelled.")

        code != null && verifier != null -> recover(WebAuthState.SignedOut("Sign-in failed. Try again.")) {
            val session = exchange(code, verifier)
            saveSession(session)
            connect(session)
        }

        else -> null
    }

    private fun takeVerifier(): String? = sessionGet(KEY_VERIFIER).also { sessionRemove(KEY_VERIFIER) }

    /** The answer the sign-in window ([openSignInWindow]) handed back, while signed out. */
    private suspend fun finishSignIn(code: String?, error: String?) = mutex.withLock {
        if (mutableState.value !is WebAuthState.SignedOut) return@withLock
        val verifier = takeVerifier()
        mutableState.value = WebAuthState.Starting
        mutableState.value = signedInWith(code, error, verifier) ?: WebAuthState.SignedOut("Sign-in failed. Try again.")
    }

    /**
     * Leaves the page for the identity provider; it comes back to [server] with `?code=…`. In the Samsung TV app
     * ([hasTvBridge]) the identity provider opens in a window of the app's own, which hands the code back here and
     * closes; until it does, or if it is closed with Back, the sign-in screen stays as it was.
     */
    suspend fun signIn() {
        val verifier = randomVerifier()
        val challenge = pkceChallenge(verifier)
        sessionSet(KEY_VERIFIER, verifier)
        val url = "$server/auth/login?redirect_uri=${encodeUriComponent("$server/")}" +
            "&code_challenge=${encodeUriComponent(challenge)}"
        if (!hasTvBridge()) {
            navigateTo(url)
        } else if (!openSignInWindow(url) { code, error -> scope.launch { finishSignIn(code, error) } }) {
            throw WebApiException("The sign-in window did not open.")
        }
    }

    suspend fun signOut() = mutex.withLock {
        val active = mutableState.value as? WebAuthState.SignedIn ?: return@withLock
        val session = currentSession ?: return@withLock
        mutableState.value = recover(active.copy(error = "Could not sign out.")) {
            withApi(session.token) { client ->
                val response = client.auth.revokeSession()
                if (!response.success && response.status != HTTP_UNAUTHORIZED) {
                    throw WebApiException("Session revocation failed")
                }
            }
            listOf(KEY_PROFILE, KEY_NAME, KEY_TOKEN).forEach(::localRemove)
            host.signOut(connections)
            currentSession = null
            WebAuthState.SignedOut()
        }
    }

    suspend fun startPlayback(videoId: String): PlaybackOutputBody = withSignedInApi { client ->
        val response = client.videos.startPlayback(videoId)
        if (!response.success) throw WebApiException("Could not start playback.")
        response.body()
    }

    suspend fun <T> withSignedInApi(block: suspend (QuayApiClient) -> T): T {
        val session = mutex.withLock { currentSession } ?: throw WebApiException("Not signed in.")
        return withApi(session.token, block)
    }

    private suspend fun connect(session: WebSession): WebAuthState.SignedIn {
        val store = host.connectSession(
            connections,
            QuaySessionConfig(
                serverBaseUrl = server,
                profileId = ProfileId(session.profile),
                accessTokenProvider = { session.token },
                syncEndpointProvider = {
                    withApi(session.token) { client ->
                        val response = client.auth.issueSyncToken()
                        if (!response.success) throw WebApiException("Sync token request failed (${response.status})")
                        val body = response.body()
                        PowerSyncCredentials(endpoint = body.endpoint, token = body.token)
                    }
                },
            ),
        )
        currentSession = session
        return WebAuthState.SignedIn(session.name, store)
    }

    private suspend fun exchange(code: String, verifier: String): WebSession = withApi(token = null) { client ->
        val response = client.auth.exchangeLoginCode(SessionInputBody(code = code, codeVerifier = verifier))
        if (!response.success) throw WebApiException("Sign-in exchange failed (${response.status})")
        val body = response.body()
        WebSession(
            profile = body.profile.id,
            name = body.profile.displayName ?: body.profile.username,
            token = body.token,
        )
    }

    private suspend fun <T> withApi(token: String?, block: suspend (QuayApiClient) -> T): T {
        val client = QuayApiClient(server, { token })
        return try {
            block(client)
        } finally {
            client.close()
        }
    }

    private fun loadSession(): WebSession? {
        val profile = localGet(KEY_PROFILE) ?: return null
        val name = localGet(KEY_NAME) ?: return null
        val token = localGet(KEY_TOKEN) ?: return null
        return WebSession(profile, name, token)
    }

    private fun saveSession(session: WebSession) {
        localSet(KEY_PROFILE, session.profile)
        localSet(KEY_NAME, session.name)
        localSet(KEY_TOKEN, session.token)
    }

    private suspend fun recover(fallback: WebAuthState, block: suspend () -> WebAuthState): WebAuthState = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") _: Exception,
    ) {
        fallback
    }

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val KEY_VERIFIER = "quay.pkce_verifier"
        const val KEY_PROFILE = "quay.profile"
        const val KEY_NAME = "quay.name"
        const val KEY_TOKEN = "quay.token"
    }
}
