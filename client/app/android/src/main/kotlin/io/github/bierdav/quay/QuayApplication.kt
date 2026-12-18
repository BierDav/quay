package io.github.bierdav.quay

import android.app.Application
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import quay.data.di.ActiveProfileHost
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.SharedPreferencesLanguageStore
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.restore.UiStateKeeper

class QuayApplication : Application() {
    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val profileHost = ActiveProfileHost(scope = appScope)

    internal lateinit var phoneAuth: PhoneAuth
        private set

    /** A TV's pairing, from poll to kept session, outside any screen or activity. */
    internal val tvPairing = TvPairingRunner(appScope)

    /** This phone's or TV's Quay Connect. */
    internal val connect by lazy { AndroidConnect(this) }

    /** This device's app language, shared by every activity. */
    internal val languageSettings by lazy { LanguageSettings(SharedPreferencesLanguageStore(this)) }

    private val uiStateStorage by lazy { SharedPreferencesUiStateStorage(this) }
    private val uiStates = mutableMapOf<String, UiStateKeeper>()

    /** Where [profileId]'s app stood, for the pages and the player alike; one per profile while the process lives. */
    internal fun uiState(profileId: String): UiStateKeeper = synchronized(uiStates) {
        uiStates.getOrPut(profileId) { UiStateKeeper(uiStateStorage, profileId) }
    }

    /** Saves where every open profile's app stands, as an activity goes to the background. */
    internal fun saveUiState() {
        synchronized(uiStates) { uiStates.values.toList() }.forEach { it.save() }
    }

    override fun onCreate() {
        super.onCreate()
        PhoneDownloads.init(this)
        phoneAuth = PhoneAuth(this, profileHost, DatabaseDriverFactory(applicationContext))
        appScope.launch { phoneAuth.start() }
        // Downloads the app was quit in the middle of carry on once a profile is open to fetch them as.
        appScope.launch {
            phoneAuth.state.first { it is PhoneAuthState.SignedIn }
            PhoneDownloads.engine.resumeInterrupted()
        }
        connect.init()
    }
}
