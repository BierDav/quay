package quay.telemetry

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import curtains.Curtains
import curtains.OnRootViewsChangedListener
import curtains.keyEventInterceptors
import curtains.phoneWindow
import curtains.touchEventInterceptors
import io.sentry.Sentry
import io.sentry.android.core.SentryAndroid

/** Telemetry of the phone and TV app: [version] is the app's, and [development] marks builds that aren't released. */
fun androidTelemetry(app: Application, version: String, development: Boolean): TelemetrySetup {
    val gate = ReplayGate()
    return TelemetrySetup(TelemetryApp.ANDROID, PreferencesTelemetryStore(app)) { config ->
        SentryAndroid.init(app) { options ->
            options.useQuay(if (development) config.copy(environment = "development") else config, version)
            options.sessionReplay.apply {
                sessionSampleRate = 1.0
                onErrorSampleRate = 1.0
                // The library's names and artwork are what a replay is for; a password field shows dots by itself.
                setMaskAllText(false)
                setMaskAllImages(false)
            }
        }
        gate.open()
        SentrySink(onClose = gate::close)
    }
}

/**
 * Lets the replay record only around touches and keys ([ReplayWindow]), in every window of the app. Runs on the main
 * thread, where input arrives.
 */
private class ReplayGate {
    private val main = Handler(Looper.getMainLooper())
    private var window = ReplayWindow()
    private var watching = false

    @Volatile private var opened = false
    private val pauseWhenIdle = Runnable(::checkIdle)
    private val rootViews = OnRootViewsChangedListener { view, added -> if (added) watch(view) }

    fun open() {
        opened = true
        main.post {
            if (!watching) {
                watching = true
                Curtains.rootViews.forEach(::watch)
                Curtains.onRootViewsChangedListeners += rootViews
            }
            // The replay is a new one. It records the app coming up, too.
            window = ReplayWindow()
            interaction()
        }
    }

    fun close() {
        opened = false
        main.removeCallbacks(pauseWhenIdle)
    }

    private fun watch(root: View) {
        val phoneWindow = root.phoneWindow ?: return
        phoneWindow.touchEventInterceptors += curtains.OnTouchEventListener { interaction() }
        phoneWindow.keyEventInterceptors += curtains.KeyEventInterceptor { event, dispatch ->
            interaction()
            dispatch(event)
        }
    }

    private fun interaction() {
        if (!opened) return
        val replay = Sentry.replay()
        when (window.interaction(SystemClock.elapsedRealtime())) {
            ReplayStep.CONTINUE -> return

            ReplayStep.RESUME -> replay.resume()

            ReplayStep.START -> {
                replay.stop()
                replay.start()
                replay.resume()
            }
        }
        checkIdle()
    }

    private fun checkIdle() {
        main.removeCallbacks(pauseWhenIdle)
        if (!opened) return
        val left = window.remainingMs(SystemClock.elapsedRealtime())
        if (left == null) Sentry.replay().pause() else main.postDelayed(pauseWhenIdle, left)
    }
}

private class PreferencesTelemetryStore(context: Context) : TelemetryStore {
    private val preferences = context.getSharedPreferences("quay_telemetry", Context.MODE_PRIVATE)

    override var saved: String?
        get() = preferences.getString(KEY, null)
        set(value) = preferences.edit().putString(KEY, value).apply()

    private companion object {
        const val KEY = "config"
    }
}
