package quay.tizen.auth

import com.powersync.connectors.PowerSyncCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import quay.api.QuayApiClient
import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.SessionDTO
import quay.data.di.ActiveProfileHost
import quay.data.di.QuaySessionConfig
import quay.data.model.ProfileId
import quay.data.profiles.SavedProfile
import quay.data.profiles.SavedProfiles
import quay.data.profiles.refreshAvatars
import quay.data.profiles.savedAvatar
import quay.data.repository.LibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.data.sync.QuayConnectionFactory
import quay.ui.shared.pairing.QuayTvPairingApi
import quay.ui.shared.pairing.TvPairing
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.toChoices

sealed interface TizenAuthState {
    data object Starting : TizenAuthState

    /** Several profiles are signed in on this TV: whoever uses it picks theirs, or adds another. */
    class ChoosingProfile(val profiles: List<ProfileChoice>, val error: String? = null) : TizenAuthState

    /**
     * [server] is the one to sign in to, or with [askServer] what the address field shows: there is no address yet, or
     * someone is changing it. [canGoBack]: [TizenAuth.back] leads to the profiles signed in here, or with [askServer] to
     * the code for the address in use.
     */
    class SignedOut(
        val server: String,
        val error: String? = null,
        val canGoBack: Boolean = false,
        val askServer: Boolean = server.isEmpty(),
    ) : TizenAuthState

    class SignedIn(val name: String, val server: String, val store: ProfileSyncStore, val error: String? = null) : TizenAuthState
}

/**
 * Who is signed in on this TV, as PhoneAuth keeps it on Android, with one difference: there is no web page in the app
 * to sign in on, so another device approves the TV's code ([pair]). Each profile keeps its own session, and the server
 * it is for, in [store].
 */
class TizenAuth(
    private val host: ActiveProfileHost,
    private val connections: QuayConnectionFactory,
    private val store: ProfileStore,
    private val address: ServerAddress,
    /** What the phone shows when it asks whether to sign this TV in. */
    deviceName: String,
) {
    private val deviceName = deviceName.trim().take(MAX_NAME).ifEmpty { "Samsung TV" }
    private val mutex = Mutex()
    private val identity by lazy { ConnectIdentity(store.connectDeviceId(), deviceName, ConnectDevice.Kind.TV) }

    /** Loaded by start() off the drawing thread before any profile can be shown. */
    internal val connectIdentity: ConnectIdentity get() = identity
    private val mutableState = MutableStateFlow<TizenAuthState>(TizenAuthState.Starting)
    val state: StateFlow<TizenAuthState> = mutableState.asStateFlow()
    private val mutableProfiles = MutableStateFlow<List<ProfileChoice>>(emptyList())

    /** The profiles signed in here, the open one among them. */
    val profiles: StateFlow<List<ProfileChoice>> = mutableProfiles.asStateFlow()
    private var currentSession: SavedProfile? = null

    /** The open profile's library. */
    val library: LibraryRepository get() = host.libraryRepository

    /** Opens the default or only profile kept here, or asks which one or to sign in. Works without the server. */
    suspend fun start() = mutex.withLock {
        if (mutableState.value != TizenAuthState.Starting) return@withLock
        connectIdentity
        val kept = store.load()
        mutableProfiles.value = kept.toChoices()
        val only = kept.atStartup()
        mutableState.value = when {
            only != null -> recover(notOpened(kept, only)) { connect(only) }
            kept.profiles.isNotEmpty() -> choosing(kept)
            else -> signedOut()
        }
    }

    /** Makes [input] the server to sign in to, while signed out. Its code shows next. */
    suspend fun useServer(input: String) = mutex.withLock {
        if (mutableState.value !is TizenAuthState.SignedOut) return@withLock
        val server = httpsOrigin(input)
        mutableState.value = when {
            server == null -> askingServer(input, "Enter a valid HTTPS server address.")
            runCatching { address.save(server) }.isFailure -> askingServer(server, "Could not save the server address.")
            else -> signedOut()
        }
    }

    /** Asks for another server address, while signed out. [back] keeps the one there is. */
    suspend fun changeServer() = mutex.withLock {
        if (mutableState.value is TizenAuthState.SignedOut) mutableState.value = askingServer(address.load())
    }

    /**
     * The code another device approves to sign this TV in to [server]; [runner] keeps it going while the sign-in screen
     * comes and goes. The state becomes [TizenAuthState.SignedIn] by itself.
     */
    fun pair(runner: TvPairingRunner, server: String): TvPairing =
        runner.pair(server, { QuayTvPairingApi(server, deviceName) }) { approvedOn, session -> signInPaired(approvedOn, session) }

    /** Signs in with [session], which another device approved on [server]. True once signed in with it. */
    suspend fun signInPaired(server: String, session: SessionDTO): Boolean = mutex.withLock {
        // Someone may be changing the server meanwhile: only an approval for the one in use counts.
        val signedOut = (mutableState.value as? TizenAuthState.SignedOut)?.takeIf { it.server == server && !it.askServer }
            ?: return@withLock false
        val paired = SavedProfile(
            server = server,
            profileId = session.profile.id,
            name = session.profile.displayName ?: session.profile.username,
            token = session.token,
            avatar = session.profile.savedAvatar(),
        )
        // Kept only once its profile opened, so a failure leaves nothing behind.
        val failed = TizenAuthState.SignedOut(server, "Sign-in failed. Try again.", signedOut.canGoBack)
        mutableState.value = recover(failed) {
            // An update that builds in another address leaves this TV on the server it uses.
            address.save(server)
            openKept(paired, store.load().signedIn(paired))
        }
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
                if (open != null) listOf(open) else store.load().profiles.filter { it.avatar == null }
            }
            refreshAvatars(asked, ask = { profile, block -> withApi(profile, block) }) { profile, avatar ->
                mutex.withLock {
                    val kept = store.load().withAvatar(profile, avatar)
                    save(kept)
                    val picker = mutableState.value as? TizenAuthState.ChoosingProfile
                    if (picker != null) mutableState.value = choosing(kept, picker.error)
                }
            }
        }
    }

    /** What the screens do with the profiles signed in here, each in [scope]. */
    fun actions(scope: CoroutineScope): ProfileActions = object : ProfileActions {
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
            scope.launch { this@TizenAuth.signOut(profile) }
        }
    }

    /** Whether a profile is open or being picked, rather than one opening or signing in just now. */
    private fun canLeaveProfile() =
        mutableState.value is TizenAuthState.ChoosingProfile || mutableState.value is TizenAuthState.SignedIn

    /** Opens [choice], one of the profiles signed in here, with its own session, closing the one open. */
    suspend fun choose(choice: ProfileChoice) = mutex.withLock {
        if (!canLeaveProfile()) return@withLock
        val kept = store.load()
        val profile = kept.find(choice.server, choice.id) ?: return@withLock
        if (currentSession?.sameAs(profile) == true) return@withLock
        mutableState.value = TizenAuthState.Starting
        mutableState.value = recover(choosing(kept, "Could not open ${profile.name}'s profile.")) {
            closeProfile()
            openKept(profile, kept.using(profile))
        }
    }

    /** Opens [choice] at startup from now on, without asking who is watching; null asks again. */
    suspend fun openAtStartup(choice: ProfileChoice?) = mutex.withLock {
        val before = store.load()
        val kept = before.withDefault(choice?.let { before.find(it.server, it.id) })
        // Not kept, it shows as it was.
        if (runCatching { save(kept) }.isFailure) return@withLock
        val picker = mutableState.value as? TizenAuthState.ChoosingProfile
        if (picker != null) mutableState.value = choosing(kept, picker.error)
    }

    /** Signs in another profile, beside those signed in here; the one open closes for it. */
    suspend fun addProfile() = mutex.withLock {
        if (!canLeaveProfile()) return@withLock
        closeProfile()
        mutableState.value = signedOut()
    }

    /** Closes the profile that is open and shows the ones signed in here. */
    suspend fun showProfiles() = mutex.withLock {
        if (mutableState.value !is TizenAuthState.SignedIn) return@withLock
        closeProfile()
        mutableState.value = choosing(store.load())
    }

    /** Leaves changing the server's address for the code, and signing in another profile for the profiles signed in here. */
    suspend fun back() = mutex.withLock {
        val signedOut = mutableState.value as? TizenAuthState.SignedOut ?: return@withLock
        if (!signedOut.canGoBack) return@withLock
        mutableState.value =
            if (signedOut.askServer && address.load().isNotEmpty()) signedOut() else choosing(store.load())
    }

    /** Ends [choice]'s session on the server and forgets it here, open or not; the other profiles stay. */
    suspend fun signOut(choice: ProfileChoice) = mutex.withLock {
        val before = mutableState.value
        val session = store.load().find(choice.server, choice.id) ?: return@withLock
        val open = currentSession?.sameAs(session) == true
        val error = "Could not sign out. Try again when online."
        val failed = when (before) {
            is TizenAuthState.SignedIn -> TizenAuthState.SignedIn(before.name, before.server, before.store, error)
            is TizenAuthState.ChoosingProfile -> TizenAuthState.ChoosingProfile(before.profiles, error)
            else -> return@withLock
        }
        mutableState.value = recover(failed) {
            withApi(session) { client ->
                val response = client.auth.revokeSession()
                // 401: the session had ended already.
                check(response.success || response.status == HTTP_UNAUTHORIZED) { "Session revocation failed" }
            }
            val left = store.load().signedOut(session)
            save(left)
            if (open) closeProfile()
            when {
                !open && before is TizenAuthState.SignedIn -> TizenAuthState.SignedIn(before.name, before.server, before.store)
                left.profiles.isEmpty() -> signedOut()
                else -> choosing(left)
            }
        }
    }

    /**
     * Calls the server as [profile], which must be the profile open now: whatever another profile left running gets no
     * answer with this one's session.
     */
    suspend fun <T> withSignedInApi(profile: String, block: suspend (QuayApiClient) -> T): T {
        val session = checkNotNull(mutex.withLock { currentSession }) { "Not signed in." }
        check(session.profileId == profile) { "Another profile is open now." }
        return withApi(session, block)
    }

    private fun save(kept: SavedProfiles) {
        store.save(kept)
        mutableProfiles.value = kept.toChoices()
    }

    private fun signedOut() = TizenAuthState.SignedOut(address.load(), canGoBack = store.load().profiles.isNotEmpty())

    private fun askingServer(shown: String, error: String? = null) = TizenAuthState.SignedOut(
        shown,
        error,
        canGoBack = address.load().isNotEmpty() || store.load().profiles.isNotEmpty(),
        askServer = true,
    )

    /** What shows when [only] couldn't open at startup: the picker, if there are others to open instead. */
    private fun notOpened(kept: SavedProfiles, only: SavedProfile): TizenAuthState = if (kept.profiles.size > 1) {
        choosing(kept, "Could not open ${only.name}'s profile.")
    } else {
        TizenAuthState.SignedOut(address.load(), "Could not open your profile.")
    }

    private fun choosing(kept: SavedProfiles, error: String? = null) = TizenAuthState.ChoosingProfile(kept.toChoices(), error)

    private suspend fun closeProfile() {
        if (currentSession == null) return
        currentSession = null
        host.signOut(connections, clearPersistedSession = false)
    }

    /** Opens [session] and keeps [kept]. When keeping them fails, the profile closes again: it shows as failed. */
    private suspend fun openKept(session: SavedProfile, kept: SavedProfiles): TizenAuthState.SignedIn {
        val signedIn = connect(session)
        val failure = runCatching { save(kept) }.exceptionOrNull()
        if (failure != null) {
            closeProfile()
            throw failure
        }
        return signedIn
    }

    private suspend fun connect(session: SavedProfile): TizenAuthState.SignedIn {
        val store = host.connectSession(
            connections,
            QuaySessionConfig(
                serverBaseUrl = session.server,
                profileId = ProfileId(session.profileId),
                accessTokenProvider = { session.token },
                syncEndpointProvider = {
                    withApi(session) { client ->
                        val response = client.auth.issueSyncToken()
                        check(response.success) { "Sync token request failed (${response.status})" }
                        val body = response.body()
                        PowerSyncCredentials(endpoint = body.endpoint, token = body.token)
                    }
                },
            ),
        )
        currentSession = session
        return TizenAuthState.SignedIn(session.name, session.server, store)
    }

    private suspend fun <T> withApi(session: SavedProfile, block: suspend (QuayApiClient) -> T): T {
        val client = QuayApiClient(session.server, { session.token })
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

        /** The server refuses a longer one. */
        const val MAX_NAME = 60
    }
}
