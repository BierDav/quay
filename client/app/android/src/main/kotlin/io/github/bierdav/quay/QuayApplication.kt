package io.github.bierdav.quay

import android.app.Application
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import quay.data.di.ActiveProfileHost
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.SharedPreferencesLanguageStore
import quay.ui.shared.pairing.TvPairingRunner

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

    override fun onCreate() {
        super.onCreate()
        PhoneDownloads.init(this)
        phoneAuth = PhoneAuth(this, profileHost, DatabaseDriverFactory(applicationContext))
        appScope.launch { phoneAuth.start() }
        connect.init()
    }
}
