package quay.web

import com.powersync.connectors.PowerSyncCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import quay.api.QuayApiClient
import quay.api.generated.models.PlaybackOutputBody
import quay.api.generated.models.SessionDTO
import quay.api.generated.models.SessionInputBody
import quay.data.di.ActiveProfileHost
import quay.data.di.QuaySessionConfig
import quay.data.model.ProfileId
import quay.data.profiles.SavedProfile
import quay.data.profiles.SavedProfiles
import quay.data.profiles.refreshAvatars
import quay.data.profiles.savedAvatar
import quay.data.sync.ProfileSyncStore
import quay.data.sync.QuayConnectionFactory
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.toChoices

internal sealed interface WebAuthState {
    data object Starting : WebAuthState

    /** Several profiles are signed in in this browser: whoever uses it picks theirs, or adds another. */
    data class ChoosingProfile(val profiles: List<ProfileChoice>, val error: String? = null) : WebAuthState

    /** [canGoBack]: other profiles are signed in here, so signing in adds one and may be left for them. */
    data class SignedOut(val error: String? = null, val canGoBack: Boolean = false) : WebAuthState
    data class SignedIn(val name: String, val store: ProfileSyncStore, val error: String? = null) : WebAuthState
}

/** Thrown when a Quay API call made on behalf of the browser session fails. */
internal class WebApiException(message: String) : IllegalStateException(message)

/**
 * Signs in to the Quay server this page was loaded from, through the same quickme.at OpenID Connect flow as the
 * apps: `/auth/login` sends the browser to the identity provider, which returns to this page with a one-time code
 * that is exchanged (with the PKCE verifier kept in `sessionStorage`) for a Quay session token kept in
 * `localStorage`. Several profiles may be signed in this way, each with its own token; with several and no
 * default among them, the page asks at every start which one to open, and only that one reaches the server.
 */
internal class WebAuth(
    private val host: ActiveProfileHost,
    private val connections: QuayConnectionFactory,
    val server: String,
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<WebAuthState>(WebAuthState.Starting)
    val state = mutableState.asStateFlow()
    private val mutableProfiles = MutableStateFlow<List<ProfileChoice>>(emptyList())

    /** The profiles signed in here, the open one among them. */
    val profiles = mutableProfiles.asStateFlow()
    private var currentSession: SavedProfile? = null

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
        val profiles = loadProfiles()
        mutableProfiles.value = profiles.toChoices()
        val canGoBack = profiles.profiles.isNotEmpty()
        val only = profiles.atStartup()
        mutableState.value = when {
            error == "access_denied" -> WebAuthState.SignedOut("This account does not have access to Quay.", canGoBack)

            error != null -> WebAuthState.SignedOut("Sign-in was cancelled.", canGoBack)

            code != null && verifier != null -> recover(
                WebAuthState.SignedOut("Sign-in failed. Try again.", canGoBack),
            ) {
                val session = exchange(code, verifier)
                saveProfiles(profiles.signedIn(session))
                connect(session)
            }

            only != null -> recover(notOpened(profiles, only)) { connect(only) }

            canGoBack -> choosing(profiles)

            else -> WebAuthState.SignedOut()
        }
    }

    /**
     * Keeps the photos the picker shows, for as long as it runs: the open profile's is asked for each time it opens,
     * and on the picker only those never asked for, so a profile that isn't open stays quiet otherwise.
     */
    suspend fun keepAvatars() {
        state.map {
            when (it) {
                is WebAuthState.ChoosingProfile -> it::class
                is WebAuthState.SignedIn -> it.store
                else -> null
            }
        }.distinctUntilChanged().collectLatest { showing ->
            if (showing == null) return@collectLatest
            val profiles = mutex.withLock {
                currentSession?.let(::listOf) ?: loadProfiles().profiles.filter { it.avatar == null }
            }
            refreshAvatars(profiles, ask = { profile, block -> withApi(profile.token, block) }) { profile, avatar ->
                mutex.withLock {
                    val kept = loadProfiles().withAvatar(profile, avatar)
                    saveProfiles(kept)
                    val picker = mutableState.value as? WebAuthState.ChoosingProfile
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
            scope.launch { this@WebAuth.signOut(profile) }
        }
    }

    /** Whether a profile is open or being picked, rather than one opening or signing in just now. */
    private fun canLeaveProfile() =
        mutableState.value is WebAuthState.ChoosingProfile || mutableState.value is WebAuthState.SignedIn

    /** Opens [choice], one of the profiles signed in here, with its own session, closing the one open. */
    suspend fun choose(choice: ProfileChoice) = mutex.withLock {
        if (!canLeaveProfile()) return@withLock
        val profiles = loadProfiles()
        val profile = profiles.find(choice.server, choice.id) ?: return@withLock
        if (currentSession?.sameAs(profile) == true) return@withLock
        mutableState.value = WebAuthState.Starting
        mutableState.value = recover(choosing(profiles, "Could not open ${profile.name}'s profile.")) {
            closeProfile()
            openKept(profile, profiles.using(profile))
        }
    }

    /** Opens [choice] at startup from now on, without asking who is watching; null asks again. */
    suspend fun openAtStartup(choice: ProfileChoice?) = mutex.withLock {
        val profiles = loadProfiles()
        val kept = profiles.withDefault(choice?.let { profiles.find(it.server, it.id) })
        // Not kept, it shows as it was.
        if (runCatching { saveProfiles(kept) }.isFailure) return@withLock
        val picker = mutableState.value as? WebAuthState.ChoosingProfile
        if (picker != null) mutableState.value = choosing(kept, picker.error)
    }

    /** Signs in another profile, beside those signed in here; the one open closes for it. */
    suspend fun addProfile() = mutex.withLock {
        if (!canLeaveProfile()) return@withLock
        closeProfile()
        mutableState.value = WebAuthState.SignedOut(canGoBack = true)
    }

    /** Leaves signing in another profile for the profiles signed in here. */
    suspend fun back() = mutex.withLock {
        val signedOut = mutableState.value as? WebAuthState.SignedOut ?: return@withLock
        if (signedOut.canGoBack) mutableState.value = choosing(loadProfiles())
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
        val signedOut = mutableState.value as? WebAuthState.SignedOut ?: return@withLock false
        val paired = session.toSavedProfile()
        // The session is kept only once its profile opened, so a failure leaves nothing behind to retry it with.
        mutableState.value = recover(WebAuthState.SignedOut("Sign-in failed. Try again.", signedOut.canGoBack)) {
            openKept(paired, loadProfiles().signedIn(paired))
        }
        mutableState.value is WebAuthState.SignedIn
    }

    /** Leaves the page for the identity provider; it comes back to [server] with `?code=…`. */
    suspend fun signIn() {
        val verifier = randomVerifier()
        val challenge = pkceChallenge(verifier)
        sessionSet(KEY_VERIFIER, verifier)
        // Adding a profile asks the identity provider to sign in afresh, not to reuse the account it remembers.
        val fresh = if (loadProfiles().profiles.isNotEmpty()) "&prompt=login" else ""
        navigateTo(
            "$server/auth/login?redirect_uri=${encodeUriComponent("$server/")}" +
                "&code_challenge=${encodeUriComponent(challenge)}$fresh",
        )
    }

    /** Signs [choice] out of this browser, open or not; the other profiles signed in here stay. */
    suspend fun signOut(choice: ProfileChoice) = mutex.withLock {
        val before = mutableState.value
        val profiles = loadProfiles()
        val session = profiles.find(choice.server, choice.id) ?: return@withLock
        val open = currentSession?.sameAs(session) == true
        val failed = when (before) {
            is WebAuthState.SignedIn -> before.copy(error = "Could not sign out. Try again when online.")
            is WebAuthState.ChoosingProfile -> before.copy(error = "Could not sign out. Try again when online.")
            else -> return@withLock
        }
        mutableState.value = recover(failed) {
            withApi(session.token) { client ->
                val response = client.auth.revokeSession()
                if (!response.success && response.status != HTTP_UNAUTHORIZED) {
                    throw WebApiException("Session revocation failed")
                }
            }
            // Read again: another tab may have changed them meanwhile.
            val left = loadProfiles().signedOut(session)
            saveProfiles(left)
            if (open) closeProfile()
            when {
                !open && before is WebAuthState.SignedIn -> before.copy(error = null)
                left.profiles.isEmpty() -> WebAuthState.SignedOut()
                else -> choosing(left)
            }
        }
    }

    suspend fun startPlayback(videoId: String, profile: String): PlaybackOutputBody =
        withSignedInApi(profile) { client ->
            val response = client.videos.startPlayback(videoId)
            if (!response.success) throw WebApiException("Could not start playback.")
            response.body()
        }

    /**
     * Calls the server as [profile], which must be the profile open now: whatever another profile left running gets
     * no answer with this one's session.
     */
    suspend fun <T> withSignedInApi(profile: String, block: suspend (QuayApiClient) -> T): T {
        val session = mutex.withLock { currentSession } ?: throw WebApiException("Not signed in.")
        if (session.profileId != profile) throw WebApiException("Another profile is open now.")
        return withApi(session.token, block)
    }

    /** What shows when [only] couldn't open at startup: the picker, if there are others to open instead. */
    private fun notOpened(profiles: SavedProfiles, only: SavedProfile): WebAuthState = if (profiles.profiles.size > 1) {
        choosing(profiles, "Could not open ${only.name}'s profile.")
    } else {
        WebAuthState.SignedOut("Could not open your profile.")
    }

    /** The profiles signed in here, as the picker shows them, and [error] if opening one failed. */
    private fun choosing(profiles: SavedProfiles, error: String? = null) = WebAuthState.ChoosingProfile(
        profiles.toChoices(),
        error,
    )

    /** Closes the open profile's store and session, if any, for a local one that holds nothing of it. */
    private suspend fun closeProfile() {
        if (currentSession == null) return
        currentSession = null
        host.signOut(connections, clearPersistedSession = false)
    }

    /**
     * Opens [session] and keeps [profiles]; when keeping them fails, the profile closes again, so what shows as
     * failed is not open behind it.
     */
    private suspend fun openKept(session: SavedProfile, profiles: SavedProfiles): WebAuthState.SignedIn {
        val signedIn = connect(session)
        runCatching { saveProfiles(profiles) }.onFailure {
            closeProfile()
            throw it
        }
        return signedIn
    }

    private suspend fun connect(session: SavedProfile): WebAuthState.SignedIn {
        val store = host.connectSession(
            connections,
            QuaySessionConfig(
                serverBaseUrl = server,
                profileId = ProfileId(session.profileId),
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

    private suspend fun exchange(code: String, verifier: String): SavedProfile = withApi(token = null) { client ->
        val response = client.auth.exchangeLoginCode(SessionInputBody(code = code, codeVerifier = verifier))
        if (!response.success) throw WebApiException("Sign-in exchange failed (${response.status})")
        response.body().toSavedProfile()
    }

    private fun SessionDTO.toSavedProfile() = SavedProfile(
        server = server,
        profileId = profile.id,
        name = profile.displayName ?: profile.username,
        token = token,
        avatar = profile.savedAvatar(),
    )

    private suspend fun <T> withApi(token: String?, block: suspend (QuayApiClient) -> T): T {
        val client = QuayApiClient(server, { token })
        return try {
            block(client)
        } finally {
            client.close()
        }
    }

    /**
     * The profiles signed in here, of this page's server only; the one session kept before there could be several
     * becomes the first.
     */
    private fun loadProfiles(): SavedProfiles {
        localGet(KEY_PROFILES)?.let { kept ->
            val all = SavedProfiles.decode(kept)
            return all.copy(profiles = all.profiles.filter { it.server == server })
        }
        val kept = keptBefore()?.let { SavedProfiles().signedIn(it) } ?: return SavedProfiles()
        saveProfiles(kept)
        return kept
    }

    /** The one session this browser kept before there could be several, if any. */
    private fun keptBefore(): SavedProfile? {
        val profile = localGet(KEY_PROFILE)
        val name = localGet(KEY_NAME)
        val token = localGet(KEY_TOKEN)
        return if (profile != null && name != null &&
            token != null
        ) {
            SavedProfile(server, profile, name, token)
        } else {
            null
        }
    }

    private fun saveProfiles(profiles: SavedProfiles) {
        localSet(KEY_PROFILES, profiles.encode())
        // The single session kept before goes: from now on the list is all there is.
        listOf(KEY_PROFILE, KEY_NAME, KEY_TOKEN).forEach(::localRemove)
        mutableProfiles.value = profiles.toChoices()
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
        const val KEY_PROFILES = "quay.profiles"
    }
}
