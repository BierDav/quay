package quay.web

import com.powersync.connectors.PowerSyncCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import quay.api.QuayApiClient
import quay.api.generated.models.PlaybackOutputBody
import quay.api.generated.models.SessionDTO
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
 * `localStorage`.
 */
internal class WebAuth(
    private val host: ActiveProfileHost,
    private val connections: QuayConnectionFactory,
    val server: String,
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<WebAuthState>(WebAuthState.Starting)
    val state = mutableState.asStateFlow()
    private var currentSession: WebSession? = null

    private val mutablePairCode = MutableStateFlow<String?>(null)

    /**
     * The code of a TV waiting to be signed in, from the address its QR code opens (`/pair?code=…`); kept in
     * `sessionStorage` through a normal sign-in first. Null when there is none, or once it was answered.
     */
    val pairCode = mutablePairCode.asStateFlow()

    suspend fun start() = mutex.withLock {
        if (mutableState.value != WebAuthState.Starting) return@withLock
        // /pair's `code` is a TV's pairing code, not a sign-in code; the app itself lives at the root.
        if (pagePath() == PAIR_PATH) {
            sessionSet(KEY_PAIR_CODE, queryParameter("code").orEmpty())
            replaceAddress("/")
        }
        mutablePairCode.value = sessionGet(KEY_PAIR_CODE)
        val code = queryParameter("code")
        val error = queryParameter("error")
        if (code != null || error != null) clearQuery()
        val verifier = sessionGet(KEY_VERIFIER)
        sessionRemove(KEY_VERIFIER)
        mutableState.value = when {
            error == "access_denied" -> WebAuthState.SignedOut("This account does not have access to Quay.")

            error != null -> WebAuthState.SignedOut("Sign-in was cancelled.")

            code != null && verifier != null -> recover(WebAuthState.SignedOut("Sign-in failed. Try again.")) {
                val session = exchange(code, verifier)
                saveSession(session)
                connect(session)
            }

            else -> loadSession()?.let { session ->
                recover(WebAuthState.SignedOut("Could not open your profile.")) { connect(session) }
            } ?: WebAuthState.SignedOut()
        }
    }

    /** Forgets the waiting TV's code once it was answered or dismissed. */
    fun dismissPairing() {
        sessionRemove(KEY_PAIR_CODE)
        mutablePairCode.value = null
    }

    /**
     * Signs in with [session], which another device approved for this TV (see [quay.ui.shared.pairing.TvPairing]);
     * it is kept like a session from the normal sign-in. True once signed in with it.
     */
    suspend fun signInPaired(session: SessionDTO): Boolean = mutex.withLock {
        if (mutableState.value !is WebAuthState.SignedOut) return@withLock false
        val paired = session.toWebSession()
        // The session is kept only once its profile opened, so a failure leaves nothing behind to retry it with.
        mutableState.value = recover(WebAuthState.SignedOut("Sign-in failed. Try again.")) {
            connect(paired).also { saveSession(paired) }
        }
        mutableState.value is WebAuthState.SignedIn
    }

    /** Leaves the page for the identity provider; it comes back to [server] with `?code=…`. */
    suspend fun signIn() {
        val verifier = randomVerifier()
        val challenge = pkceChallenge(verifier)
        sessionSet(KEY_VERIFIER, verifier)
        navigateTo(
            "$server/auth/login?redirect_uri=${encodeUriComponent("$server/")}" +
                "&code_challenge=${encodeUriComponent(challenge)}",
        )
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
        response.body().toWebSession()
    }

    private fun SessionDTO.toWebSession() = WebSession(
        profile = profile.id,
        name = profile.displayName ?: profile.username,
        token = token,
    )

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
        const val KEY_PAIR_CODE = "quay.pair_code"
        const val PAIR_PATH = "/pair"
        const val KEY_PROFILE = "quay.profile"
        const val KEY_NAME = "quay.name"
        const val KEY_TOKEN = "quay.token"
    }
}
