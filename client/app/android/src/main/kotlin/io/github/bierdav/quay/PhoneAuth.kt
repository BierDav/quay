package io.github.bierdav.quay

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.util.Base64
import com.powersync.DatabaseDriverFactory
import com.powersync.connectors.PowerSyncCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import quay.api.QuayApiClient
import quay.api.generated.models.IntroInterval
import quay.api.generated.models.PlaybackOutputBody
import quay.api.generated.models.SessionDTO
import quay.api.generated.models.SessionInputBody
import quay.data.di.ActiveProfileHost
import quay.data.di.QuaySessionConfig
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.data.sync.profileDatabaseFilename
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

internal sealed interface PhoneAuthState {
    data object Starting : PhoneAuthState
    data class SignedOut(val server: String, val error: String? = null) : PhoneAuthState
    data class SignedIn(val name: String, val server: String, val store: ProfileSyncStore, val error: String? = null) :
        PhoneAuthState
}

private data class PhoneSession(val server: String, val profile: String, val name: String, val token: String)

internal class PhoneAuth(
    private val app: Application,
    private val host: ActiveProfileHost,
    private val driver: DatabaseDriverFactory,
) {
    private val mutex = Mutex()
    private val prefs = app.getSharedPreferences("quay_phone", Application.MODE_PRIVATE)
    private val mutableState = MutableStateFlow<PhoneAuthState>(PhoneAuthState.Starting)
    val state = mutableState.asStateFlow()
    private var currentSession: PhoneSession? = null

    suspend fun start() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (mutableState.value != PhoneAuthState.Starting) return@withLock
            val session = loadSession()
            if (session == null) {
                host.openLocal(driver)
                mutableState.value = PhoneAuthState.SignedOut(server())
            } else {
                mutableState.value = recover(PhoneAuthState.SignedOut(session.server, "Could not open your profile.")) {
                    connect(session)
                }
            }
        }
    }

    suspend fun startSignIn(serverInput: String): Uri? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val server = httpsOrigin(serverInput)
            if (server == null) {
                mutableState.value = PhoneAuthState.SignedOut(serverInput, "Enter a valid HTTPS server address.")
                return@withLock null
            }
            val verifier = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })
            val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
            checkSaved(prefs.edit().putString(PENDING_SERVER, server).putString(VERIFIER, verifier).commit())
            mutableState.value = PhoneAuthState.SignedOut(server)
            Uri.parse(server).buildUpon()
                .appendPath("auth").appendPath("login")
                .appendQueryParameter("redirect_uri", "quay://auth")
                .appendQueryParameter("code_challenge", challenge)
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
            if (callback.getQueryParameter("error") == "access_denied") {
                prefs.edit().remove(PENDING_SERVER).remove(VERIFIER).apply()
                mutableState.value = PhoneAuthState.SignedOut(server, "This account does not have access to Quay.")
                return@withLock
            }
            val code = callback.getQueryParameters("code").singleOrNull() ?: return@withLock
            mutableState.value = PhoneAuthState.Starting
            mutableState.value = recover(PhoneAuthState.SignedOut(server, "Sign-in failed. Try signing in again.")) {
                val session = exchange(server, code, verifier)
                checkSaved(
                    prefs.edit().putString(
                        SERVER,
                        session.server,
                    ).putString(PROFILE, session.profile).putString(NAME, session.name)
                        .putString(TOKEN, session.token).putString(SESSION_SERVER, session.server)
                        .remove(PENDING_SERVER).remove(VERIFIER).commit(),
                )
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
            mutableState.value = if (server == null) {
                PhoneAuthState.SignedOut(input, "Enter a valid HTTPS server address.")
            } else {
                val edit = prefs.edit().putString(SERVER, server)
                // A session kept for another server must never be sent to this one: it goes with the switch.
                if (keptSessionServer()?.let(::httpsOrigin) != server) {
                    edit.remove(PROFILE).remove(NAME).remove(TOKEN).remove(SESSION_SERVER)
                }
                if (edit.commit()) {
                    PhoneAuthState.SignedOut(server)
                } else {
                    PhoneAuthState.SignedOut(server, "Could not save the server address.")
                }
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
            val paired = PhoneSession(
                server,
                session.profile.id,
                session.profile.displayName ?: session.profile.username,
                session.token,
            )
            mutableState.value = PhoneAuthState.Starting
            mutableState.value = recover(PhoneAuthState.SignedOut(server, "Sign-in failed. Try signing in again.")) {
                // The session is kept, with its own server, only once its profile opened; if keeping it fails,
                // the profile closes again, so no state is left that a restart would resume with.
                val signedIn = connect(paired)
                val saved = prefs.edit().putString(SERVER, paired.server).putString(SESSION_SERVER, paired.server)
                    .putString(PROFILE, paired.profile).putString(NAME, paired.name).putString(TOKEN, paired.token)
                    .commit()
                if (!saved) {
                    currentSession = null
                    host.signOut(driver)
                    throw IOException("Could not save credentials")
                }
                signedIn
            }
            mutableState.value is PhoneAuthState.SignedIn
        }
    }

    suspend fun signOut() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val active = mutableState.value as? PhoneAuthState.SignedIn ?: return@withLock
            val session = currentSession ?: return@withLock
            mutableState.value = recover(active.copy(error = "Could not sign out. Try again when online.")) {
                withApi(session.server, session.token) { client ->
                    val response = client.auth.revokeSession()
                    if (!response.success && response.status != 401) throw IOException("Session revocation failed")
                }
                checkSaved(
                    prefs.edit().remove(PROFILE).remove(NAME).remove(TOKEN).remove(SESSION_SERVER).remove(VERIFIER)
                        .putLong(CLEAR_EPOCH, prefs.getLong(CLEAR_EPOCH, 0) + 1).commit(),
                )
                host.signOut(driver)
                SQLiteDatabase.deleteDatabase(
                    File(app.noBackupFilesDir, profileDatabaseFilename(ProfileId(session.profile))),
                )
                currentSession = null
                PhoneAuthState.SignedOut(session.server)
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

    internal suspend fun <T> withSignedInApi(block: suspend (QuayApiClient) -> T): T = withContext(Dispatchers.IO) {
        val session = mutex.withLock { currentSession } ?: throw IOException("Sign in to Quay first.")
        withApi(session.server, session.token, block)
    }

    private suspend fun exchange(server: String, code: String, verifier: String): PhoneSession =
        withApi(server, null) { client ->
            val response = client.auth.exchangeLoginCode(SessionInputBody(code = code, codeVerifier = verifier))
            if (!response.success) throw IOException("Login-code exchange failed")
            val result = response.body()
            PhoneSession(
                server,
                result.profile.id,
                result.profile.displayName ?: result.profile.username,
                result.token,
            )
        }

    private suspend fun connect(session: PhoneSession): PhoneAuthState.SignedIn {
        val store = host.connectSession(
            driver,
            QuaySessionConfig(
                serverBaseUrl = session.server,
                profileId = ProfileId(session.profile),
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
            ),
        )
        currentSession = session
        return PhoneAuthState.SignedIn(session.name, session.server, store)
    }

    private fun loadSession(): PhoneSession? {
        val profile = prefs.getString(PROFILE, null) ?: return null
        val token = prefs.getString(TOKEN, null) ?: return null
        val server = keptSessionServer()?.let(::httpsOrigin) ?: return null
        return PhoneSession(server, profile, prefs.getString(NAME, null) ?: "Quay user", token)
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
