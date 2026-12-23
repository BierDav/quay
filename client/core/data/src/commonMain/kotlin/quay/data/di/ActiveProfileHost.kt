package quay.data.di

import androidx.paging.PagingData
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.sync.SyncOptions
import io.ktor.client.engine.HttpClientEngine
import io.ktor.http.URLProtocol
import io.ktor.http.parseUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.core.scope.Scope
import org.koin.dsl.koinApplication
import quay.api.QuayApiClient
import quay.api.TokenProvider
import quay.data.db.WatchProgress
import quay.data.model.EpisodeId
import quay.data.model.ProfileId
import quay.data.model.TitleDetail
import quay.data.model.TitleId
import quay.data.model.TitleSummary
import quay.data.repository.LibraryRepository
import quay.data.repository.ProgressRepository
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.data.sync.QuayConnectionFactory
import quay.data.sync.profileDatabaseFilename
import kotlin.time.Instant

/**
 * Runtime configuration for activating an authenticated remote profile session on
 * [ActiveProfileHost]. Production callers omit custom engines/transports so [QuayApiClient]
 * and PowerSync use the real platform HTTP and sync-stream transports.
 */
class QuaySessionConfig(
    val serverBaseUrl: String,
    val profileId: ProfileId,
    val accessTokenProvider: () -> String?,
    val syncEndpointProvider: suspend () -> PowerSyncCredentials,
    val storeOptions: ProfileSyncStoreOptions = ProfileSyncStoreOptions(),
    val syncOptions: SyncOptions = SyncOptions(),
)

/**
 * Standard configuration keys used by shipped shells (Android/TV `SharedPreferences` and
 * macOS environment variables) to bootstrap an authenticated sync session on launch.
 */
object QuaySessionKeys {
    const val SERVER_URL = "QUAY_SERVER_URL"
    const val PROFILE_ID = "QUAY_PROFILE_ID"
    const val ACCESS_TOKEN = "QUAY_ACCESS_TOKEN"
    const val SYNC_ENDPOINT = "QUAY_SYNC_ENDPOINT"
    const val SYNC_TOKEN = "QUAY_SYNC_TOKEN"
}

/**
 * Thrown when persisting or clearing session credentials in [QuaySessionStore] fails.
 */
class SessionPersistenceException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * Persistence boundary for bootstrap session configuration (e.g., Android `SharedPreferences`,
 * or an in-memory backing map in tests). Implementations must persist [clear] synchronously
 * before returning `true` so a process restart immediately after sign-out never restores a
 * cleared session, and return `false` when persistence fails.
 */
interface QuaySessionStore {
    fun load(): QuaySessionConfig?
    fun clear(): Boolean
}

/**
 * [QuaySessionStore] backed by key-value callbacks over [QuaySessionKeys].
 */
class KeyValueSessionStore(
    private val readValue: (String) -> String?,
    private val clearValues: () -> Boolean = { true },
) : QuaySessionStore {
    override fun load(): QuaySessionConfig? = parseBootstrapSession(readValue)

    override fun clear(): Boolean = clearValues()
}

private fun String.isValidHttpUrl(): Boolean {
    val parsed = parseUrl(this) ?: return false
    val isHttp = parsed.protocol == URLProtocol.HTTP || parsed.protocol == URLProtocol.HTTPS
    return isHttp && parsed.host.isNotBlank()
}

/**
 * Parses an optional authenticated [QuaySessionConfig] from a key-value source (such as
 * environment variables on desktop or preferences on Android/TV). Returns `null` unless
 * every required field is present, non-blank, and uses a valid HTTP(S) URL with a host.
 */
fun parseBootstrapSession(readValue: (String) -> String?): QuaySessionConfig? {
    val serverUrl = readValue(QuaySessionKeys.SERVER_URL)?.trim().orEmpty()
    val profileId = readValue(QuaySessionKeys.PROFILE_ID)?.trim().orEmpty()
    val accessToken = readValue(QuaySessionKeys.ACCESS_TOKEN)?.trim().orEmpty()
    val syncEndpoint = readValue(QuaySessionKeys.SYNC_ENDPOINT)?.trim().orEmpty()
    val syncToken = readValue(QuaySessionKeys.SYNC_TOKEN)?.trim().orEmpty()
    val hasRequiredFields = listOf(profileId, accessToken, syncToken).all { it.isNotEmpty() }
    val hasValidUrls = serverUrl.isValidHttpUrl() && syncEndpoint.isValidHttpUrl()
    if (!hasValidUrls || !hasRequiredFields) {
        return null
    }
    return QuaySessionConfig(
        serverBaseUrl = serverUrl,
        profileId = ProfileId(profileId),
        accessTokenProvider = { accessToken },
        syncEndpointProvider = {
            PowerSyncCredentials(endpoint = syncEndpoint, token = syncToken)
        },
    )
}

/**
 * Application-level host owning the active Koin [ProfileSession] scope and its underlying
 * [ProfileSyncStore]. Exposes reactive [LibraryRepository] and [ProgressRepository] facades
 * that switch cleanly whenever the active profile store opens locally, connects an authenticated
 * sync session, signs out, or closes — without blocking the UI thread during SQLite boot.
 *
 * All lifecycle transitions are serialized under [switchMutex] so concurrent startup, sign-in,
 * sign-out, and shutdown calls can never interleave, double-open the same SQLite file, or leak
 * handles.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ActiveProfileHost(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val sessionStore: QuaySessionStore? = null,
) {
    private data class ActiveHandle(
        val store: ProfileSyncStore,
        val koinScope: Scope,
        val libraryRepository: LibraryRepository,
        val progressRepository: ProgressRepository,
        val ownedApiClient: QuayApiClient?,
    )

    private val koinApp = koinApplication { modules(quayDataModule()) }
    private val switchMutex = Mutex()
    private val active = MutableStateFlow<ActiveHandle?>(null)
    private var scopeCounter = 0
    private var closed = false

    /** See [setSyncPaused]. */
    private var syncPaused = false

    val activeStore: ProfileSyncStore?
        get() = active.value?.store

    val libraryRepository: LibraryRepository = object : LibraryRepository {
        override fun watchLibrary(): Flow<PagingData<TitleSummary>> = active.flatMapLatest { handle ->
            handle?.libraryRepository?.watchLibrary() ?: flowOf(PagingData.empty())
        }

        override fun watchNewest(limit: Int): Flow<List<TitleSummary>> = active.flatMapLatest { handle ->
            handle?.libraryRepository?.watchNewest(limit) ?: flowOf(emptyList())
        }

        override fun watchTitle(titleId: TitleId): Flow<TitleDetail?> = active.flatMapLatest { handle ->
            handle?.libraryRepository?.watchTitle(titleId) ?: flowOf(null)
        }
    }

    val progressRepository: ProgressRepository = object : ProgressRepository {
        override fun watchProfileProgress(profileId: ProfileId): Flow<List<WatchProgress>> =
            active.flatMapLatest { handle ->
                handle?.progressRepository?.watchProfileProgress(profileId) ?: flowOf(emptyList())
            }

        override suspend fun saveProgress(
            profileId: ProfileId,
            titleId: TitleId,
            episodeId: EpisodeId?,
            positionSeconds: Double,
            durationSeconds: Double?,
            watched: Boolean,
            now: Instant,
        ): String {
            val handle = checkNotNull(active.value) {
                "No active ProfileSyncStore attached to ActiveProfileHost"
            }
            return handle.progressRepository.saveProgress(
                profileId = profileId,
                titleId = titleId,
                episodeId = episodeId,
                positionSeconds = positionSeconds,
                durationSeconds = durationSeconds,
                watched = watched,
                now = now,
            )
        }
    }

    /**
     * Boots from the configured [sessionStore] (serialized under [switchMutex] so a concurrent
     * [signOut] cannot be overridden by an earlier boot), falling back to an isolated offline-first
     * local SQLite store when no persisted session exists.
     */
    suspend fun openOrConnect(
        connectionFactory: QuayConnectionFactory,
        localProfileId: ProfileId = LOCAL_PROFILE_ID,
        localOptions: ProfileSyncStoreOptions = ProfileSyncStoreOptions(),
    ): ProfileSyncStore = switchMutex.withLock {
        checkNotClosedLocked()
        val session = sessionStore?.load()
        if (session != null) {
            connectSessionWithOwnedClientLocked(connectionFactory = connectionFactory, config = session)
        } else {
            openLocalLocked(
                connectionFactory = connectionFactory,
                profileId = localProfileId,
                options = localOptions,
            )
        }
    }

    /**
     * Boots into an authenticated connected [ProfileSyncStore] when [session] is provided,
     * or falls back to an isolated offline-first local SQLite store when signed out.
     */
    suspend fun openOrConnect(
        connectionFactory: QuayConnectionFactory,
        session: QuaySessionConfig?,
        localProfileId: ProfileId = LOCAL_PROFILE_ID,
        localOptions: ProfileSyncStoreOptions = ProfileSyncStoreOptions(),
    ): ProfileSyncStore = switchMutex.withLock {
        checkNotClosedLocked()
        if (session != null) {
            connectSessionWithOwnedClientLocked(connectionFactory = connectionFactory, config = session)
        } else {
            openLocalLocked(
                connectionFactory = connectionFactory,
                profileId = localProfileId,
                options = localOptions,
            )
        }
    }

    /**
     * Opens a local offline-first [ProfileSyncStore] backed by PowerSync SQLite and attaches
     * it as the active Koin [ProfileSession] scope.
     */
    suspend fun openLocal(
        connectionFactory: QuayConnectionFactory,
        profileId: ProfileId = LOCAL_PROFILE_ID,
        options: ProfileSyncStoreOptions = ProfileSyncStoreOptions(),
    ): ProfileSyncStore = switchMutex.withLock {
        checkNotClosedLocked()
        openLocalLocked(
            connectionFactory = connectionFactory,
            profileId = profileId,
            options = options,
        )
    }

    /**
     * Opens an authenticated profile's isolated PowerSync SQLite database, constructs a real
     * [QuayApiClient] on the platform Ktor HTTP engine, connects PowerSync's sync stream and
     * upload loop, and switches the active Koin [ProfileSession] scope to that profile.
     */
    suspend fun connectSession(connectionFactory: QuayConnectionFactory, config: QuaySessionConfig): ProfileSyncStore =
        switchMutex.withLock {
            checkNotClosedLocked()
            connectSessionWithOwnedClientLocked(connectionFactory = connectionFactory, config = config)
        }

    internal suspend fun connectSession(
        connectionFactory: QuayConnectionFactory,
        config: QuaySessionConfig,
        apiClient: QuayApiClient,
    ): ProfileSyncStore = switchMutex.withLock {
        checkNotClosedLocked()
        connectSessionLocked(
            connectionFactory = connectionFactory,
            config = config,
            apiClient = apiClient,
            ownedApiClient = null,
        )
    }

    internal suspend fun connectSession(
        connectionFactory: QuayConnectionFactory,
        config: QuaySessionConfig,
        engine: HttpClientEngine,
    ): ProfileSyncStore = switchMutex.withLock {
        checkNotClosedLocked()
        connectSessionWithOwnedClientLocked(
            connectionFactory = connectionFactory,
            config = config,
            engine = engine,
        )
    }

    /**
     * Switches the active profile to [store], creating a fresh Koin [ProfileSession] scope
     * and closing any previously attached scope, database, and owned API client cleanly.
     */
    suspend fun attach(store: ProfileSyncStore) {
        var attached = false
        try {
            switchMutex.withLock {
                checkNotClosedLocked()
                swapActiveLocked(store = store, ownedApiClient = null)
                attached = true
            }
        } finally {
            if (!attached) {
                withContext(NonCancellable) {
                    switchMutex.withLock {
                        if (active.value?.store !== store) {
                            store.close()
                        }
                    }
                }
            }
        }
    }

    /**
     * Disconnects the active store's live PowerSync sync stream while keeping local SQLite open.
     */
    suspend fun disconnect() {
        switchMutex.withLock {
            active.value?.store?.disconnect()
        }
    }

    /**
     * Pauses the sync stream of the active profile, and of every profile connected from now on, while [paused]: such
     * as while nobody uses the app, which then neither keeps a connection open nor applies what other devices change.
     * See [ProfileSyncStore.setPaused].
     */
    suspend fun setSyncPaused(paused: Boolean) {
        switchMutex.withLock {
            syncPaused = paused
            active.value?.store?.setPaused(paused)
        }
    }

    /**
     * Clears persisted session state (when a [sessionStore] is configured and
     * [clearPersistedSession] is `true`), disconnects and closes any active authenticated profile
     * store, and falls back to an isolated local offline-first store on [connectionFactory].
     *
     * @throws SessionPersistenceException if [sessionStore] fails to durably clear credentials.
     */
    suspend fun signOut(
        connectionFactory: QuayConnectionFactory,
        localProfileId: ProfileId = LOCAL_PROFILE_ID,
        localOptions: ProfileSyncStoreOptions = ProfileSyncStoreOptions(),
        clearPersistedSession: Boolean = true,
    ): ProfileSyncStore = switchMutex.withLock {
        checkNotClosedLocked()
        if (clearPersistedSession) {
            val cleared = sessionStore?.clear() ?: true
            if (!cleared) {
                throw SessionPersistenceException("Failed to clear persisted Quay session credentials")
            }
        }
        clearActiveLocked()
        openLocalLocked(
            connectionFactory = connectionFactory,
            profileId = localProfileId,
            options = localOptions,
        )
    }

    /**
     * Closes the active [ProfileSyncStore], any owned [QuayApiClient], the Koin container,
     * and the internal coroutine scope. Safe to invoke more than once.
     */
    suspend fun close() {
        withContext(NonCancellable) {
            switchMutex.withLock {
                if (closed) {
                    return@withLock
                }
                closed = true
                try {
                    clearActiveLocked()
                } finally {
                    try {
                        koinApp.close()
                    } finally {
                        scope.cancel()
                    }
                }
            }
        }
    }

    private fun checkNotClosedLocked() {
        if (closed) {
            throw CancellationException("ActiveProfileHost is closed")
        }
    }

    private suspend fun openLocalLocked(
        connectionFactory: QuayConnectionFactory,
        profileId: ProfileId,
        options: ProfileSyncStoreOptions,
    ): ProfileSyncStore {
        closeIfSameDatabaseLocked(profileId = profileId, options = options)
        var store: ProfileSyncStore? = null
        var attached = false
        try {
            val opened = ProfileSyncStore.openLocal(
                profileId = profileId,
                connectionFactory = connectionFactory,
                scope = scope,
                options = options,
            )
            store = opened
            swapActiveLocked(store = opened, ownedApiClient = null)
            attached = true
            return opened
        } finally {
            if (!attached) {
                withContext(NonCancellable) {
                    store?.close()
                }
            }
        }
    }

    private suspend fun connectSessionWithOwnedClientLocked(
        connectionFactory: QuayConnectionFactory,
        config: QuaySessionConfig,
        engine: HttpClientEngine? = null,
    ): ProfileSyncStore {
        val apiClient = QuayApiClient(
            baseUrl = config.serverBaseUrl,
            tokenProvider = TokenProvider { config.accessTokenProvider() },
            engine = engine,
        )
        return connectSessionLocked(
            connectionFactory = connectionFactory,
            config = config,
            apiClient = apiClient,
            ownedApiClient = apiClient,
        )
    }

    private suspend fun connectSessionLocked(
        connectionFactory: QuayConnectionFactory,
        config: QuaySessionConfig,
        apiClient: QuayApiClient,
        ownedApiClient: QuayApiClient?,
    ): ProfileSyncStore {
        var store: ProfileSyncStore? = null
        var attached = false
        try {
            closeIfSameDatabaseLocked(profileId = config.profileId, options = config.storeOptions)
            val opened = ProfileSyncStore.open(
                profileId = config.profileId,
                connectionFactory = connectionFactory,
                apiClient = apiClient,
                syncEndpointProvider = config.syncEndpointProvider,
                scope = scope,
                options = config.storeOptions,
            )
            store = opened
            opened.setPaused(syncPaused)
            opened.connect(options = config.syncOptions)
            swapActiveLocked(store = opened, ownedApiClient = ownedApiClient)
            attached = true
            return opened
        } finally {
            if (!attached) {
                withContext(NonCancellable) {
                    try {
                        store?.close()
                    } finally {
                        ownedApiClient?.close()
                    }
                }
            }
        }
    }

    private suspend fun closeIfSameDatabaseLocked(profileId: ProfileId, options: ProfileSyncStoreOptions) {
        val current = active.value ?: return
        val targetFilename = options.dbFilename ?: profileDatabaseFilename(profileId)
        if (current.store.dbFilename == targetFilename && current.store.dbDirectory == options.dbDirectory) {
            clearActiveLocked()
        }
    }

    private suspend fun swapActiveLocked(store: ProfileSyncStore, ownedApiClient: QuayApiClient?) {
        if (active.value?.store === store) {
            return
        }
        store.setPaused(syncPaused)
        scopeCounter += 1
        val koinScope = koinApp.koin.createScope<ProfileSession>(
            scopeId = "profile-${store.profileId.value}-$scopeCounter",
            source = store.session,
        )
        val next = ActiveHandle(
            store = store,
            koinScope = koinScope,
            libraryRepository = koinScope.get(),
            progressRepository = koinScope.get(),
            ownedApiClient = ownedApiClient,
        )
        val previous = active.value
        active.value = next
        if (previous != null) {
            closeHandle(previous, keepStore = store, keepApiClient = ownedApiClient)
        }
    }

    private suspend fun clearActiveLocked() {
        val previous = active.value ?: return
        active.value = null
        closeHandle(previous, keepStore = null, keepApiClient = null)
    }

    private suspend fun closeHandle(
        handle: ActiveHandle,
        keepStore: ProfileSyncStore?,
        keepApiClient: QuayApiClient?,
    ) {
        withContext(NonCancellable) {
            try {
                handle.koinScope.close()
            } finally {
                try {
                    if (handle.store !== keepStore) {
                        try {
                            if (handle.store.connector != null) {
                                handle.store.disconnect()
                            }
                        } finally {
                            handle.store.close()
                        }
                    }
                } finally {
                    if (handle.ownedApiClient != null && handle.ownedApiClient !== keepApiClient) {
                        handle.ownedApiClient.close()
                    }
                }
            }
        }
    }

    companion object {
        val LOCAL_PROFILE_ID: ProfileId = ProfileId("local")
    }
}
