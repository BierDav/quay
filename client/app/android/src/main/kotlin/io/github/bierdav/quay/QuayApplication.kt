package io.github.bierdav.quay

import android.app.Application
import android.content.SharedPreferences
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import quay.data.di.ActiveProfileHost
import quay.data.di.KeyValueSessionStore
import quay.data.di.QuaySessionConfig
import quay.data.di.QuaySessionKeys
import quay.data.di.QuaySessionStore

/**
 * Application entry point owning the process-wide [ActiveProfileHost] backed by real
 * PowerSync SQLite (`DatabaseDriverFactory`) and Koin's `quayDataModule()` [ProfileSession] scope.
 * Shared by both Android phone ([MainActivity]) and Android TV ([TvActivity]).
 */
class QuayApplication : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val lifecycleDispatcher = Dispatchers.IO.limitedParallelism(1)
    private lateinit var driverFactory: DatabaseDriverFactory

    private val sessionStore: QuaySessionStore = KeyValueSessionStore(
        readValue = { key -> sessionPrefs().getString(key, null) },
        clearValues = {
            // SharedPreferencesImpl clears in-memory keys before writing to disk; if a prior
            // commit() failed, in-memory keys are already absent while the old XML file remains on
            // disk. Incrementing a monotonic clear epoch forces SharedPreferencesImpl to mark the
            // transaction dirty and perform a real synchronous disk rewrite on every retry.
            val prefs = sessionPrefs()
            val nextEpoch = prefs.getLong(CLEAR_EPOCH_KEY, 0L) + 1L
            prefs.edit()
                .clear()
                .putLong(CLEAR_EPOCH_KEY, nextEpoch)
                .commit()
        },
    )

    val profileHost: ActiveProfileHost = ActiveProfileHost(
        scope = appScope,
        sessionStore = sessionStore,
    )

    override fun onCreate() {
        super.onCreate()
        driverFactory = DatabaseDriverFactory(applicationContext)
        appScope.launch(lifecycleDispatcher) {
            profileHost.openOrConnect(connectionFactory = driverFactory)
        }
    }

    /**
     * Activates an authenticated remote profile session on the real platform HTTP and
     * PowerSync sync transports, switching both phone and TV reactive repositories live.
     */
    fun connectSession(config: QuaySessionConfig) {
        appScope.launch(lifecycleDispatcher) {
            profileHost.connectSession(
                connectionFactory = driverFactory,
                config = config,
            )
        }
    }

    /**
     * Clears persisted session credentials synchronously, disconnects the active remote profile
     * session, and falls back to the local offline store.
     *
     * @return `true` when persisted credentials were durably cleared and sign-out was scheduled;
     * `false` if committing the `SharedPreferences` removal failed so the caller can surface an
     * error and retry without falsely reporting sign-out success.
     */
    fun signOut(): Boolean {
        if (!sessionStore.clear()) {
            return false
        }
        appScope.launch(lifecycleDispatcher) {
            profileHost.signOut(
                connectionFactory = driverFactory,
                clearPersistedSession = false,
            )
        }
        return true
    }

    private fun sessionPrefs(): SharedPreferences = getSharedPreferences(SESSION_PREFS_NAME, MODE_PRIVATE)

    companion object {
        private const val SESSION_PREFS_NAME = "quay_session"
        private const val CLEAR_EPOCH_KEY = "QUAY_CLEAR_EPOCH"
    }
}
