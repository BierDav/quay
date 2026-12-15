package io.github.bierdav.quay

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectDevice
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.connect.ApiConnectServer
import quay.ui.shared.connect.ConnectHost
import quay.ui.shared.connect.ConnectReceiver
import quay.ui.shared.connect.QuayConnect
import quay.ui.shared.connect.connectDeviceName
import quay.ui.shared.connect.toConnectPlayback
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * The phone's or TV's Quay Connect, one per process: online while the signed-in app is in front or plays,
 * carrying out commands in [PhonePlaybackActivity], and reporting what it plays.
 */
internal class AndroidConnect(private val app: QuayApplication) : Application.ActivityLifecycleCallbacks {
    /** Whether this is a TV, which plays what is started on it instead of handing it to the active device. */
    val isTv: Boolean = app.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    private val hostState = MutableStateFlow<ConnectHost?>(null)

    /** The signed-in profile's Connect, or null while signed out. */
    val host: StateFlow<ConnectHost?> = hostState.asStateFlow()

    private var store: ProfileSyncStore? = null
    private var started = 0
    private var playing: PhonePlayback? = null
    private var closePlayer: () -> Unit = {}
    private var idle: Job? = null

    /** Commands arrive on the stream's thread; the player and activities live on the main one. */
    private val main = Handler(Looper.getMainLooper())

    private val receiver = object : ConnectReceiver {
        override fun play(request: PlaybackRequest) {
            main.post { open(request) }
        }

        override fun pause() {
            main.post { playing?.player?.pause() }
        }

        override fun resume() {
            main.post { playing?.player?.play() }
        }

        override fun seek(positionSeconds: Double) {
            main.post { playing?.player?.seekTo((positionSeconds * MILLIS).toLong()) }
        }

        override fun stop() {
            main.post { closePlayer() }
        }
    }

    private fun open(request: PlaybackRequest) {
        val profile = store?.profileId?.value ?: return
            closePlayer()
            app.startActivity(
                PhonePlaybackActivity.intent(
                    context = app,
                    slot = PlaybackSlot(profile, request.titleId, request.episodeId, request.videoId, request.trailer),
                    title = request.title,
                    episodeTitle = request.subtitle,
                    startPositionSeconds = request.startPositionSeconds,
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
    }

    fun init() {
        app.registerActivityLifecycleCallbacks(this)
        app.appScope.launch {
            app.phoneAuth.state.collect { auth ->
                val signedIn = (auth as? PhoneAuthState.SignedIn)?.store
                if (signedIn !== store) switchTo(signedIn)
            }
        }
    }

    private suspend fun switchTo(next: ProfileSyncStore?) = withContext(Dispatchers.Main) {
        hostState.value?.connect?.stop()
        store = next
        hostState.value = next?.let {
            val connect = QuayConnect(
                identity(),
                ApiConnectServer { block -> app.phoneAuth.withSignedInApi(block) },
                app.appScope,
                alwaysPlayHere = isTv,
            )
            connect.receiver = receiver
            ConnectHost(connect)
        }
        updateOnline()
    }

    /** Makes [playback] the player commands act on; [close] closes it. */
    fun bind(playback: PhonePlayback, close: () -> Unit) {
        playing = playback
        closePlayer = close
        updateOnline()
    }

    fun unbind(playback: PhonePlayback) {
        if (playing !== playback) return
        playing = null
        closePlayer = {}
        hostState.value?.connect?.report(null)
        updateOnline()
    }

    /** Reports what [playback] plays; called on its player's events and every second. */
    fun report(playback: PhonePlayback) {
        if (playing !== playback) return
        val player = playback.player
        hostState.value?.connect?.report(
            PlaybackRequest(
                playback.slot.titleId,
                playback.slot.episodeId,
                playback.slot.videoId,
                playback.title,
                playback.episode,
                trailer = playback.trailer,
            ).toConnectPlayback(
                positionSeconds = player.currentPosition / MILLIS,
                durationSeconds = player.duration.takeIf { it > 0 }?.let { it / MILLIS } ?: 0.0,
                paused = !player.isPlaying,
                volume = player.volume.toDouble(),
            ),
        )
    }

    /** Online while an activity is in front or something plays; offline a while after neither. */
    private fun updateOnline() {
        val connect = hostState.value?.connect ?: return
        idle?.cancel()
        if (started > 0 || playing != null) {
            connect.start()
        } else {
            idle = app.appScope.launch(Dispatchers.Main) {
                delay(OFFLINE_AFTER)
                connect.stop()
            }
        }
    }

    private fun identity(): ConnectIdentity {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = prefs.getString(KEY_DEVICE, null) ?: "android-${UUID.randomUUID()}".also {
            prefs.edit().putString(KEY_DEVICE, it).apply()
        }
        val name = Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)
            ?.takeIf { it.isNotBlank() }
            ?: Build.MODEL
        return ConnectIdentity(
            id,
            connectDeviceName(name),
            if (isTv) ConnectDevice.Kind.TV else ConnectDevice.Kind.PHONE,
        )
    }

    override fun onActivityStarted(activity: Activity) {
        started++
        updateOnline()
    }

    override fun onActivityStopped(activity: Activity) {
        started = (started - 1).coerceAtLeast(0)
        updateOnline()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private companion object {
        const val PREFS = "quay_connect"
        const val KEY_DEVICE = "device_id"
        const val MILLIS = 1_000.0
        val OFFLINE_AFTER = 60.seconds
    }
}
