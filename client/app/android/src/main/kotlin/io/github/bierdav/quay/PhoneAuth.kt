package io.github.bierdav.quay

import android.app.Application
import android.net.Uri
import android.util.Base64
import com.powersync.DatabaseDriverFactory
import com.powersync.connectors.PowerSyncCredentials
import kotlinx.coroutines.CancellationException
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
import quay.api.generated.models.PlaybackOutputBody
import quay.api.generated.models.SessionDTO
import quay.api.generated.models.SessionInputBody
import quay.data.di.ActiveProfileHost
import quay.data.di.QuaySessionConfig
import quay.data.download.StreamUrl
import quay.data.model.ProfileId
import quay.data.profiles.ProfileLoans
import quay.data.profiles.SavedProfile
import quay.data.profiles.SavedProfiles
import quay.data.profiles.refreshAvatars
import quay.data.profiles.savedAvatar
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.data.sync.profileDatabaseFiles
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.toChoices
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

internal sealed interface PhoneAuthState {
    data object Starting : PhoneAuthState

    /** Several profiles are signed in on this device: whoever uses it picks theirs, or adds another. */
    data class ChoosingProfile(val profiles: List<ProfileChoice>, val error: String? = null) : PhoneAuthState

    /** [canGoBack]: other profiles are signed in here, so signing in adds one and may be left for them. */
    data class SignedOut(val server: String, val error: String? = null, val canGoBack: Boolean = false) :
        PhoneAuthState
    data class SignedIn(val name: String, val server: String, val store: ProfileSyncStore, val error: String? = null) :
        PhoneAuthState
}

/**
 * The phone's or TV's sign-in: the profiles signed in on it, each with the session its own sign-in gave it, and the
 * one open now. With several and no default among them, it asks at every start which one to open. The one open reaches
 * the server, and another one only while an assistant's request for it runs ([lend], [askAs]). Each does with its own
 * token and database, so one profile never sees another's data.
 */
internal class PhoneAuth(
    private val app: Application,
    private val host: ActiveProfileHost,
    private val driver: DatabaseDriverFactory,
) {
    private val mutex = Mutex()
    private val prefs = app.getSharedPreferences("quay_phone", Application.MODE_PRIVATE)
    private val mutableState = MutableStateFlow<PhoneAuthState>(PhoneAuthState.Starting)
    val state = mutableState.asStateFlow()
    private val mutableProfiles = MutableStateFlow<List<ProfileChoice>>(emptyList())

    /** The profiles signed in here, the open one among them. */
    val profiles = mutableProfiles.asStateFlow()
    private var currentSession: SavedProfile? = null
    private val loans = ProfileLoans()

    suspend fun start() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (mutableState.value != PhoneAuthState.Starting) return@withLock
            val profiles = loadProfiles()
            mutableProfiles.value = profiles.toChoices()
            val only = profiles.atStartup()
            mutableState.value = when {
                only != null -> recover(notOpened(profiles, only)) {
                    connect(only)
                }

                profiles.profiles.isNotEmpty() -> {
                    host.openLocal(driver)
                    choosing(profiles)
                }

                else -> {
                    host.openLocal(driver)
                    PhoneAuthState.SignedOut(server())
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
                is PhoneAuthState.ChoosingProfile -> it::class
                is PhoneAuthState.SignedIn -> it.store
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
                    val picker = mutableState.value as? PhoneAuthState.ChoosingProfile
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
            scope.launch { this@PhoneAuth.signOut(profile) }
        }
    }

    /** Whether a profile is open or being picked, rather than one opening or signing in just now. */
    private fun canLeaveProfile() =
        mutableState.value is PhoneAuthState.ChoosingProfile || mutableState.value is PhoneAuthState.SignedIn

    /** Opens [choice], one of the profiles signed in here, with its own session, closing the one open. */
    suspend fun choose(choice: ProfileChoice) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!canLeaveProfile()) return@withLock
            val profiles = loadProfiles()
            val profile = profiles.find(choice.server, choice.id) ?: return@withLock
            if (currentSession?.sameAs(profile) == true) return@withLock
            mutableState.value = PhoneAuthState.Starting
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
            val picker = mutableState.value as? PhoneAuthState.ChoosingProfile
            if (picker != null) mutableState.value = choosing(kept, picker.error)
        }
    }

    /** Signs in another profile, beside those signed in here; the one open closes for it. */
    suspend fun addProfile() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!canLeaveProfile()) return@withLock
            closeProfile()
            mutableState.value = PhoneAuthState.SignedOut(server(), canGoBack = true)
        }
    }

    /**
     * Leaves signing in another profile for the profiles signed in here. A browser sign-in under way is given up: its
     * answer, should it still come, finds nothing waiting for it.
     */
    suspend fun back() = mutex.withLock {
        val signedOut = mutableState.value as? PhoneAuthState.SignedOut ?: return@withLock
        if (!signedOut.canGoBack) return@withLock
        prefs.edit().remove(PENDING_SERVER).remove(VERIFIER).commit()
        mutableState.value = choosing(loadProfiles())
    }

    suspend fun startSignIn(serverInput: String): Uri? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val server = httpsOrigin(serverInput)
            val canGoBack = loadProfiles().profiles.isNotEmpty()
            if (server == null) {
                mutableState.value =
                    PhoneAuthState.SignedOut(serverInput, "Enter a valid HTTPS server address.", canGoBack)
                return@withLock null
            }
            val verifier = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })
            val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
            checkSaved(prefs.edit().putString(PENDING_SERVER, server).putString(VERIFIER, verifier).commit())
            mutableState.value = PhoneAuthState.SignedOut(server, canGoBack = canGoBack)
            Uri.parse(server).buildUpon()
                .appendPath("auth").appendPath("login")
                .appendQueryParameter("redirect_uri", "quay://auth")
                .appendQueryParameter("code_challenge", challenge)
                // Adding a profile asks the identity provider to sign in afresh, not to reuse the account it remembers.
                .apply { if (canGoBack) appendQueryParameter("prompt", "login") }
                .build()
        }
    }

    suspend fun finishSignIn(callback: Uri) = withContext(Dispatchers.IO) {
        if (callback.scheme != "quay" || callback.encodedAuthority != "auth" || !callback.path.isNullOrEmpty()) {
            return@withContext
        }
        mutex.withLock {
            val verifier = prefs.getString(VERIFIER, null) ?: return@withLock
            val server = prefs.getString(PENDING_SERVER, null) ?: return@withLock
            val canGoBack = loadProfiles().profiles.isNotEmpty()
            if (callback.getQueryParameter("error") == "access_denied") {
                // The sign-in under way stays: a denial carries nothing that says which attempt it ends, and a late
                // one from an earlier attempt must not keep the newer one from finishing. It shows only on the
                // sign-in screen, never over a profile opened meanwhile.
                if (mutableState.value !is PhoneAuthState.SignedOut) return@withLock
                mutableState.value =
                    PhoneAuthState.SignedOut(server, "This account does not have access to Quay.", canGoBack)
                return@withLock
            }
            val code = callback.getQueryParameters("code").singleOrNull() ?: return@withLock
            mutableState.value = PhoneAuthState.Starting
            val failed = PhoneAuthState.SignedOut(server, "Sign-in failed. Try signing in again.", canGoBack)
            mutableState.value = recover(failed) {
                val session = exchange(server, code, verifier)
                checkSaved(
                    prefs.edit().putString(SERVER, session.server).remove(PENDING_SERVER).remove(VERIFIER).commit(),
                )
                saveProfiles(loadProfiles().signedIn(session))
                // Another profile open meanwhile closes first: only one profile is open at a time.
                closeProfile()
                connect(session)
            }
        }
    }

    /** [input] as a server address the TV can pair with, or null. */
    fun serverOrigin(input: String): String? = httpsOrigin(input)

    /** Makes [input] the server to sign in to, while signed out, without signing in yet. */
    suspend fun useServer(input: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (mutableState.value !is PhoneAuthState.SignedOut) return@withLock
            val server = httpsOrigin(input)
            val canGoBack = loadProfiles().profiles.isNotEmpty()
            // Each kept session keeps its own server, so none is ever sent to another one.
            mutableState.value = if (server == null) {
                PhoneAuthState.SignedOut(input, "Enter a valid HTTPS server address.", canGoBack)
            } else if (prefs.edit().putString(SERVER, server).commit()) {
                PhoneAuthState.SignedOut(server, canGoBack = canGoBack)
            } else {
                PhoneAuthState.SignedOut(server, "Could not save the server address.", canGoBack)
            }
        }
    }

    /**
     * Keeps [session], which another device approved for this TV, as if the TV had signed in itself; true once
     * signed in.
     */
    suspend fun signInPaired(serverInput: String, session: SessionDTO): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val server = httpsOrigin(serverInput) ?: return@withLock false
            // Only an approval for the server the TV uses now counts: the user may have switched meanwhile.
            val selected = mutableState.value as? PhoneAuthState.SignedOut ?: return@withLock false
            if (httpsOrigin(selected.server) != server) return@withLock false
            val paired = SavedProfile(
                server,
                session.profile.id,
                session.profile.displayName ?: session.profile.username,
                session.token,
                session.profile.savedAvatar(),
            )
            mutableState.value = PhoneAuthState.Starting
            val failed = PhoneAuthState.SignedOut(server, "Sign-in failed. Try signing in again.", selected.canGoBack)
            mutableState.value = recover(failed) {
                // The session is kept, with its own server, only once its profile opened; if keeping it fails,
                // the profile closes again, so no state is left that a restart would resume with.
                val signedIn = connect(paired)
                try {
                    saveProfiles(loadProfiles().signedIn(paired))
                    checkSaved(prefs.edit().putString(SERVER, paired.server).commit())
                } catch (e: IOException) {
                    closeProfile()
                    throw e
                }
                signedIn
            }
            mutableState.value is PhoneAuthState.SignedIn
        }
    }

    /** Signs [choice] out of this device, open or not, and deletes its data here; the other profiles stay. */
    suspend fun signOut(choice: ProfileChoice) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val before = mutableState.value
            val profiles = loadProfiles()
            val session = profiles.find(choice.server, choice.id) ?: return@withLock
            val open = currentSession?.sameAs(session) == true
            val failed = when (before) {
                is PhoneAuthState.SignedIn -> before.copy(error = "Could not sign out. Try again when online.")
                is PhoneAuthState.ChoosingProfile -> before.copy(error = "Could not sign out. Try again when online.")
                else -> return@withLock
            }
            mutableState.value = recover(failed) {
                loans.end(session.profileId)
                withApi(session.server, session.token) { client ->
                    val response = client.auth.revokeSession()
                    if (!response.success && response.status != 401) throw IOException("Session revocation failed")
                }
                val left = profiles.signedOut(session)
                saveProfiles(left)
                if (open) {
                    checkSaved(
                        prefs.edit().remove(VERIFIER).putLong(CLEAR_EPOCH, prefs.getLong(CLEAR_EPOCH, 0) + 1).commit(),
                    )
                    closeProfile()
                }
                // Named after the profile alone: the same one, signed in at another address, uses it too.
                if (left.profiles.none { it.profileId == session.profileId }) {
                    profileDatabaseFiles(ProfileId(session.profileId)).forEach {
                        File(app.noBackupFilesDir, it).delete()
                    }
                }
                when {
                    !open && before is PhoneAuthState.SignedIn -> before.copy(error = null)
                    left.profiles.isEmpty() -> PhoneAuthState.SignedOut(session.server)
                    else -> choosing(left)
                }
            }
        }
    }

    /**
     * The stream URL of [videoId] for this device's downloads, which belong to the device rather than a profile: as
     * the profile open now asks for it.
     */
    suspend fun downloadStreamUrl(videoId: String): StreamUrl = withContext(Dispatchers.IO) {
        val session = mutex.withLock { currentSession } ?: throw IOException("Sign in to Quay first.")
        val playback = startPlayback(videoId, session.profileId)
        // Only a ready package is downloaded, never one still being made.
        check(playback.live != true) { "This video is still being packaged" }
        StreamUrl(playback.streamUrl, playback.packageId)
    }

    suspend fun startPlayback(videoId: String, profile: String): PlaybackOutputBody =
        withSignedInApi(profile) { client ->
            val response = client.videos.startPlayback(videoId)
            if (!response.success) throw IOException("Could not start playback.")
            response.body()
        }

    /**
     * Calls the server as [profile], which must be the profile open now or the one lent ([lend]): whatever another
     * profile left running gets no answer with this one's session.
     */
    internal suspend fun <T> withSignedInApi(profile: String, block: suspend (QuayApiClient) -> T): T =
        withContext(Dispatchers.IO) {
            val sessions = mutex.withLock { listOfNotNull(currentSession, loans.lent) }
            if (sessions.isEmpty()) throw IOException("Sign in to Quay first.")
            val session = sessions.firstOrNull { it.profileId == profile }
                ?: throw IOException("Another profile is open now.")
            withApi(session.server, session.token, block)
        }

    /** Asks the server one thing as [choice], a profile signed in here, open or not. */
    suspend fun <T> askAs(choice: ProfileChoice, block: suspend (QuayApiClient) -> T): T = withContext(Dispatchers.IO) {
        val session = mutex.withLock { loadProfiles() }.find(choice.server, choice.id)
            ?: throw IOException("This profile is not signed in.")
        withApi(session.server, session.token, block)
    }

    /**
     * Runs [block] for [choice], a profile signed in here that isn't open, on its own database and with its own
     * session. The open profile goes on beside it, and what [block] opened closes with it. Null if that profile is
     * being opened or signed out here: that goes first, and stops [block].
     */
    suspend fun <T : Any> lend(choice: ProfileChoice, block: suspend (ProfileSyncStore) -> T): T? {
        val session = withContext(Dispatchers.IO) { mutex.withLock { loadProfiles() } }.find(choice.server, choice.id)
            ?: return null
        return loans.lend(session) {
            // Whoever opens or signs it out from here on ends the loan first ([connect], [signOut]).
            val free = withContext(Dispatchers.IO) {
                mutex.withLock {
                    currentSession?.profileId != session.profileId &&
                        loadProfiles().find(choice.server, choice.id)?.token == session.token
                }
            }
            if (!free) return@lend null
            val lent = ActiveProfileHost()
            try {
                block(withContext(Dispatchers.IO) { lent.connectSession(driver, config(session)) })
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { lent.close() }
            }
        }
    }

    /** What shows when [only] couldn't open at startup: the picker, if there are others to open instead. */
    private fun notOpened(profiles: SavedProfiles, only: SavedProfile): PhoneAuthState = if (profiles.profiles.size >
        1
    ) {
        choosing(profiles, "Could not open ${only.name}'s profile.")
    } else {
        PhoneAuthState.SignedOut(only.server, "Could not open your profile.")
    }

    /** The profiles signed in here, as the picker shows them, and [error] if opening one failed. */
    private fun choosing(profiles: SavedProfiles, error: String? = null) = PhoneAuthState.ChoosingProfile(
        profiles.toChoices(),
        error,
    )

    /** Closes the open profile's store and session, if any, for a local one that holds nothing of it. */
    private suspend fun closeProfile() {
        if (currentSession == null) return
        currentSession = null
        host.signOut(driver, clearPersistedSession = false)
    }

    private suspend fun exchange(server: String, code: String, verifier: String): SavedProfile =
        withApi(server, null) { client ->
            val response = client.auth.exchangeLoginCode(SessionInputBody(code = code, codeVerifier = verifier))
            if (!response.success) throw IOException("Login-code exchange failed")
            val result = response.body()
            SavedProfile(
                server,
                result.profile.id,
                result.profile.displayName ?: result.profile.username,
                result.token,
                result.profile.savedAvatar(),
            )
        }

    /**
     * Opens [session] and keeps [profiles]; when keeping them fails, the profile closes again, so what shows as
     * failed is not open behind it.
     */
    private suspend fun openKept(session: SavedProfile, profiles: SavedProfiles): PhoneAuthState.SignedIn {
        val signedIn = connect(session)
        runCatching { saveProfiles(profiles) }.onFailure {
            closeProfile()
            throw it
        }
        return signedIn
    }

    private suspend fun connect(session: SavedProfile): PhoneAuthState.SignedIn {
        loans.end(session.profileId)
        val store = host.connectSession(driver, config(session))
        currentSession = session
        return PhoneAuthState.SignedIn(session.name, session.server, store)
    }

    /** [session]'s own database, server and token. */
    private fun config(session: SavedProfile) = QuaySessionConfig(
        serverBaseUrl = session.server,
        profileId = ProfileId(session.profileId),
        accessTokenProvider = { session.token },
        syncEndpointProvider = {
            withApi(session.server, session.token) { client ->
                val response = client.auth.issueSyncToken()
                if (!response.success) throw IOException("Could not obtain sync credentials")
                val credentials = response.body()
                PowerSyncCredentials(endpoint = credentials.endpoint, token = credentials.token)
            }
        },
        storeOptions = ProfileSyncStoreOptions(dbDirectory = app.noBackupFilesDir.path),
    )

    /** The profiles signed in here; the one session kept before there could be several becomes the first. */
    private fun loadProfiles(): SavedProfiles {
        prefs.getString(PROFILES, null)?.let { return SavedProfiles.decode(it) }
        val kept = keptBefore()?.let { SavedProfiles().signedIn(it) } ?: return SavedProfiles()
        saveProfiles(kept)
        return kept
    }

    /** The one session this device kept before there could be several, if any. */
    private fun keptBefore(): SavedProfile? {
        val profile = prefs.getString(PROFILE, null)
        val token = prefs.getString(TOKEN, null)
        val server = keptSessionServer()?.let(::httpsOrigin)
        if (profile == null || token == null || server == null) return null
        return SavedProfile(server, profile, prefs.getString(NAME, null) ?: "Quay user", token)
    }

    /** Keeps [profiles], durably; the single session kept before goes, as the list is all there is now. */
    private fun saveProfiles(profiles: SavedProfiles) {
        checkSaved(
            prefs.edit().putString(PROFILES, profiles.encode())
                .remove(PROFILE).remove(NAME).remove(TOKEN).remove(SESSION_SERVER).commit(),
        )
        mutableProfiles.value = profiles.toChoices()
    }

    /**
     * The server the kept session belongs to. Installs from before it was stored kept the session's server as the
     * server address, which only changed with a new session then.
     */
    private fun keptSessionServer(): String? = prefs.getString(SESSION_SERVER, null) ?: prefs.getString(SERVER, null)

    private fun server() = prefs.getString(SERVER, null) ?: BuildConfig.QUAY_SERVER_URL

    private suspend fun <T> withApi(server: String, token: String?, block: suspend (QuayApiClient) -> T): T {
        val client = QuayApiClient(server, { token })
        try {
            return block(client)
        } finally {
            client.close()
        }
    }

    private suspend fun recover(fallback: PhoneAuthState, block: suspend () -> PhoneAuthState): PhoneAuthState = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        fallback
    }

    private fun checkSaved(saved: Boolean) {
        if (!saved) throw IOException("Could not save credentials")
    }

    private companion object {
        const val SERVER = "server"
        const val SESSION_SERVER = "session_server"
        const val PENDING_SERVER = "pending_server"
        const val VERIFIER = "verifier"
        const val PROFILE = "profile"
        const val NAME = "name"
        const val TOKEN = "token"
        const val CLEAR_EPOCH = "clear_epoch"
        const val PROFILES = "profiles"

        fun encode(bytes: ByteArray): String = Base64.encodeToString(
            bytes,
            Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING,
        )

        fun httpsOrigin(input: String): String? {
            val uri = runCatching { URI(input.trim()) }.getOrNull() ?: return null
            val valid = uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null && uri.rawPath in listOf("", "/")
            return uri.toString().trimEnd('/').takeIf { valid }
        }
    }
}
