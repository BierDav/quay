package quay.tizen.auth

import com.powersync.connectors.PowerSyncCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import quay.api.QuayApiClient
import quay.api.generated.models.SessionDTO
import quay.data.di.ActiveProfileHost
import quay.data.di.QuaySessionConfig
import quay.data.model.ProfileId
import quay.data.profiles.SavedProfile
import quay.data.profiles.SavedProfiles
import quay.data.profiles.refreshAvatars
import quay.data.profiles.savedAvatar
import quay.data.sync.ProfileSyncStore
import quay.data.sync.QuayConnectionFactory
import quay.ui.shared.pairing.QuayTvPairingApi
import quay.ui.shared.pairing.TvPairing
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.toChoice

sealed interface TizenAuthState {
    data object Starting : TizenAuthState

    /** Several profiles are signed in on this TV: whoever uses it picks theirs, or adds another. */
    class ChoosingProfile(val profiles: List<ProfileChoice>, val error: String? = null) : TizenAuthState

    /** [canGoBack]: other profiles are signed in here, so signing in adds one and may be left for them. */
    class SignedOut(val error: String? = null, val canGoBack: Boolean = false) : TizenAuthState

    class SignedIn(val name: String, val store: ProfileSyncStore, val error: String? = null) : TizenAuthState
}

/**
 * Who is signed in on this TV, as WebAuth keeps it in the browser, with one difference: there is no web page in the app
 * to sign in on, so another device approves the TV's code ([pair]). Each profile keeps its own session in [profiles].
 */
class TizenAuth(
    private val host: ActiveProfileHost,
    private val connections: QuayConnectionFactory,
    private val profiles: ProfileStore,
    /** The origin of the Quay server, as in `https://quay.example.com`. */
    val server: String,
    /** What the phone shows when it asks whether to sign this TV in. */
    private val deviceName: String,
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<TizenAuthState>(TizenAuthState.Starting)
    val state: StateFlow<TizenAuthState> = mutableState.asStateFlow()
    private var currentSession: SavedProfile? = null

    /** Opens the only profile kept here, or asks which one or to sign in. Works without the server. */
    suspend fun start() = mutex.withLock {
        if (mutableState.value != TizenAuthState.Starting) return@withLock
        val kept = load()
        val only = kept.atStartup()
        mutableState.value = when {
            only != null -> recover(TizenAuthState.SignedOut("Could not open your profile.")) { connect(only) }
            kept.profiles.isNotEmpty() -> choosing(kept)
            else -> TizenAuthState.SignedOut()
        }
    }

    /**
     * The code another device approves to sign this TV in; [runner] keeps it going while the sign-in screen comes and
     * goes. The state becomes [TizenAuthState.SignedIn] by itself.
     */
    fun pair(runner: TvPairingRunner): TvPairing =
        runner.pair(server, { QuayTvPairingApi(server, deviceName) }) { _, session -> signInPaired(session) }

    /** Signs in with [session], which another device approved. True once signed in with it. */
    suspend fun signInPaired(session: SessionDTO): Boolean = mutex.withLock {
        val signedOut = mutableState.value as? TizenAuthState.SignedOut ?: return@withLock false
        val paired = SavedProfile(
            server = server,
            profileId = session.profile.id,
            name = session.profile.displayName ?: session.profile.username,
            token = session.token,
            avatar = session.profile.savedAvatar(),
        )
        // Kept only once its profile opened, so a failure leaves nothing behind.
        val failed = TizenAuthState.SignedOut("Sign-in failed. Try again.", signedOut.canGoBack)
        mutableState.value = recover(failed) { connect(paired).also { profiles.save(load().signedIn(paired)) } }
        mutableState.value is TizenAuthState.SignedIn
    }

    /**
     * Keeps the photos the picker shows, for as long as it runs: the open profile's is asked for each time it opens,
     * and on the picker only those never asked for, so a profile that isn't open stays quiet otherwise.
     */
    suspend fun keepAvatars() {
        state.map {
            when (it) {
                is TizenAuthState.ChoosingProfile -> it::class
                is TizenAuthState.SignedIn -> it.store
                else -> null
            }
        }.distinctUntilChanged().collectLatest { showing ->
            if (showing == null) return@collectLatest
            val asked = mutex.withLock {
                val open = currentSession
                if (open != null) listOf(open) else load().profiles.filter { it.avatar == null }
            }
            refreshAvatars(asked, ask = { profile, block -> withApi(profile.token, block) }) { profile, avatar ->
                mutex.withLock {
                    val kept = load().withAvatar(profile, avatar)
                    profiles.save(kept)
                    val picker = mutableState.value as? TizenAuthState.ChoosingProfile
                    if (picker != null) mutableState.value = choosing(kept, picker.error)
                }
            }
        }
    }

    /** Opens [choice], one of the profiles signed in here, with its own session. */
    suspend fun choose(choice: ProfileChoice) = mutex.withLock {
        if (mutableState.value !is TizenAuthState.ChoosingProfile) return@withLock
        val kept = load()
        val profile = kept.find(choice.server, choice.id) ?: return@withLock
        mutableState.value = TizenAuthState.Starting
        mutableState.value = recover(choosing(kept, "Could not open ${profile.name}'s profile.")) {
            connect(profile).also { profiles.save(kept.using(profile)) }
        }
    }

    /** Closes the open profile and asks which one to open. */
    suspend fun switchProfile() = mutex.withLock {
        if (mutableState.value !is TizenAuthState.SignedIn) return@withLock
        mutableState.value = TizenAuthState.Starting
        closeProfile()
        mutableState.value = choosing(load())
    }

    /** Signs in another profile, beside those signed in here. */
    suspend fun addProfile() = mutex.withLock {
        if (mutableState.value is TizenAuthState.ChoosingProfile) {
            mutableState.value = TizenAuthState.SignedOut(canGoBack = true)
        }
    }

    /** Leaves signing in another profile for the profiles signed in here. */
    suspend fun back() = mutex.withLock {
        val signedOut = mutableState.value as? TizenAuthState.SignedOut ?: return@withLock
        if (signedOut.canGoBack) mutableState.value = choosing(load())
    }

    /** Ends the open profile's session on the server and forgets it here; the other profiles stay. */
    suspend fun signOut() = mutex.withLock {
        val active = mutableState.value as? TizenAuthState.SignedIn ?: return@withLock
        val session = currentSession ?: return@withLock
        val failed = TizenAuthState.SignedIn(active.name, active.store, "Could not sign out.")
        mutableState.value = recover(failed) {
            withApi(session.token) { client ->
                val response = client.auth.revokeSession()
                // 401: the session had ended already.
                check(response.success || response.status == HTTP_UNAUTHORIZED) { "Session revocation failed" }
            }
            val left = load().signedOut(session)
            profiles.save(left)
            closeProfile()
            if (left.profiles.isEmpty()) TizenAuthState.SignedOut() else choosing(left)
        }
    }

    /**
     * Calls the server as [profile], which must be the profile open now: whatever another profile left running gets no
     * answer with this one's session.
     */
    suspend fun <T> withSignedInApi(profile: String, block: suspend (QuayApiClient) -> T): T {
        val session = checkNotNull(mutex.withLock { currentSession }) { "Not signed in." }
        check(session.profileId == profile) { "Another profile is open now." }
        return withApi(session.token, block)
    }

    /** The profiles kept here for [server]. */
    private fun load(): SavedProfiles {
        val all = profiles.load()
        return all.copy(profiles = all.profiles.filter { it.server == server })
    }

    private fun choosing(kept: SavedProfiles, error: String? = null) =
        TizenAuthState.ChoosingProfile(kept.profiles.map { it.toChoice() }, error)

    private suspend fun closeProfile() {
        if (currentSession == null) return
        currentSession = null
        host.signOut(connections, clearPersistedSession = false)
    }

    private suspend fun connect(session: SavedProfile): TizenAuthState.SignedIn {
        val store = host.connectSession(
            connections,
            QuaySessionConfig(
                serverBaseUrl = server,
                profileId = ProfileId(session.profileId),
                accessTokenProvider = { session.token },
                syncEndpointProvider = {
                    withApi(session.token) { client ->
                        val response = client.auth.issueSyncToken()
                        check(response.success) { "Sync token request failed (${response.status})" }
                        val body = response.body()
                        PowerSyncCredentials(endpoint = body.endpoint, token = body.token)
                    }
                },
            ),
        )
        currentSession = session
        return TizenAuthState.SignedIn(session.name, store)
    }

    private suspend fun <T> withApi(token: String?, block: suspend (QuayApiClient) -> T): T {
        val client = QuayApiClient(server, { token })
        return try {
            block(client)
        } finally {
            client.close()
        }
    }

    private suspend fun recover(fallback: TizenAuthState, block: suspend () -> TizenAuthState): TizenAuthState = try {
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
    }
}
