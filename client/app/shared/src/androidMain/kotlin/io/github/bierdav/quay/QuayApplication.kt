package io.github.bierdav.quay

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import quay.app.QuayUpdates
import quay.app.startUpdates
import quay.data.di.ActiveProfileHost
import quay.telemetry.TelemetryAccount
import quay.telemetry.Usage
import quay.telemetry.androidTelemetry
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.SharedPreferencesLanguageStore
import quay.ui.shared.pairing.TvPairingRunner
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.uiStateKey
import kotlin.time.Duration.Companion.seconds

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

    /**
     * Where [profileId] of [server] stood, for the pages and the player alike: one keeper per profile while the
     * process lives, so the last run's player is handed out once per process ([UiStateKeeper.takeRestoredPlayback]),
     * to whichever activity asks first: the player Android recreates, or the app reopening it.
     */
    internal fun uiState(server: String, profileId: String): UiStateKeeper = synchronized(uiStates) {
        val key = uiStateKey(server, profileId)
        uiStates.getOrPut(key) { UiStateKeeper(uiStateStorage, key) }
    }

    private fun uiStates(): List<UiStateKeeper> = synchronized(uiStates) { uiStates.values.toList() }

    override fun onCreate() {
        super.onCreate()
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        startUpdates(this, version)
        val development = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val telemetry = androidTelemetry(this, version, development)
        telemetry.startSaved()
        // The app went down once none of its activities is in sight: that's when the minute to play on starts.
        registerActivityLifecycleCallbacks(
            GoingDown { down ->
                Usage.appShown(!down)
                if (!down) appScope.launch(Dispatchers.Main) { QuayUpdates.opened() }
                uiStates().forEach { if (down) it.saveAndFreeze() else it.thaw() }
            },
        )
        installImageCache(this)
        PhoneDownloads.init(this)
        phoneAuth = PhoneAuth(this, profileHost, DatabaseDriverFactory(applicationContext))
        appScope.launch { phoneAuth.start() }
        appScope.launch { phoneAuth.keepAvatars() }
        appScope.launch(Dispatchers.Main) { telemetry.follow(phoneAuth.state.map { it.account() }) }
        // Downloads the app was quit in the middle of carry on once a profile is open to fetch them as.
        appScope.launch {
            phoneAuth.state.first { it is PhoneAuthState.SignedIn }
            PhoneDownloads.engine.resumeInterrupted()
        }
        connect.init()
        Usage.runsOn(if (connect.isTv) "android_tv" else "android")
        if (connect.isTv) withdrawAppFunctions(this)
        syncWhileInUse()
    }

    /**
     * Keeps the profile's sync stream open only while Quay is in use, and for [SYNC_PAUSE_AFTER] after, so what was
     * just written uploads. A download running in the background keeps Quay alive, and with it a stream that would
     * otherwise fetch and apply everything other devices and the server change, for hours, on battery and mobile
     * data. The app catches up once it is used again; writes made meanwhile stay queued until then.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever stops one switch, the next one is tried all the same.
    private fun syncWhileInUse() = appScope.launch {
        var first = true
        connect.inUse.collectLatest { inUse ->
            // Started in the background (a resumed download, a media button), it doesn't connect at all.
            if (!inUse && !first) delay(SYNC_PAUSE_AFTER)
            first = false
            try {
                profileHost.setSyncPaused(!inUse)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // The profile closed meanwhile; the next one connects as this says.
                Log.w("QuaySync", "Could not pause or resume sync", failure)
            }
        }
    }

    private companion object {
        val SYNC_PAUSE_AFTER = 60.seconds
    }
}

/** The server address the sign-in starts with, which the app's build sets in its manifest. */
internal fun defaultServer(context: Context): String =
    context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        .metaData?.getString("quay.server").orEmpty()

private fun PhoneAuthState.account(): TelemetryAccount? = (this as? PhoneAuthState.SignedIn)?.let {
    TelemetryAccount(it.server, it.store.profileId.value, it.name, it.store.shareUsage.enabled)
}

/**
 * Tells [onChange] true as the last started activity stops (the app went to the background, and Android may end it
 * from here on without another word) and false as one starts again.
 */
private class GoingDown(private val onChange: (down: Boolean) -> Unit) : Application.ActivityLifecycleCallbacks {
    private var started = 0

    override fun onActivityStarted(activity: Activity) {
        if (started++ == 0) onChange(false)
    }

    override fun onActivityStopped(activity: Activity) {
        if (--started == 0) onChange(true)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit
}
