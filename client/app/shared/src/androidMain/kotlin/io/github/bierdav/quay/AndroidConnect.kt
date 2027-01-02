package io.github.bierdav.quay

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectDevice
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.connect.ApiConnectServer
import quay.ui.shared.connect.ConnectDeviceStore
import quay.ui.shared.connect.ConnectHost
import quay.ui.shared.connect.ConnectReceiver
import quay.ui.shared.connect.KnownWatchPlaces
import quay.ui.shared.connect.QuayConnect
import quay.ui.shared.connect.WatchPlace
import quay.ui.shared.connect.connectDeviceName
import quay.ui.shared.connect.toConnectPlayback
import quay.ui.shared.connect.watchPlaces
import quay.ui.shared.screens.ProfileChoice
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * The phone's or TV's Quay Connect, one per process: online while the signed-in app is in front or plays,
 * carrying out commands in [PhonePlaybackActivity] (on a TV, [TvActivity]'s player), and reporting what it plays.
 *
 * A TV is a receiver first, like a Cast device: it stays online while its screen is on, also while the
 * screensaver or another app is in front ([ConnectPresenceService] keeps Quay running then), so a phone can pick it.
 * The screen governs it: when the screen goes off it goes offline, player or not. In the background it can play
 * only with "Display over other apps"; without it the TV tells the server it can't play until Quay is in front.
 */
internal class AndroidConnect(private val app: QuayApplication) : Application.ActivityLifecycleCallbacks {
    /** Whether this is a TV, which plays what is started on it instead of handing it to the active device. */
    val isTv: Boolean = app.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    private val hostState = MutableStateFlow<ConnectHost?>(null)

    /** The signed-in profile's Connect, or null while signed out. */
    val host: StateFlow<ConnectHost?> = hostState.asStateFlow()

    private val inUseState = MutableStateFlow(isTv)

    /**
     * Whether Quay is in use: on a phone, while one of its activities is in front, a player is open (also playing in
     * the background) or an assistant asks it something; a TV, which stays a Connect target in the background, always
     * is.
     */
    val inUse: StateFlow<Boolean> = inUseState.asStateFlow()

    private var store: ProfileSyncStore? = null
    private var started = 0
    private var playing by mutableStateOf<PhonePlayback?>(null)

    /** Whether a player is open, also in picture in picture. */
    val playerOpen: Boolean get() = playing != null
    private var closePlayer: () -> Unit = {}
    private var inView: () -> Boolean = { false }
    private var idle: Job? = null

    /** How many questions of assistants are being answered ([whileAsked]). */
    private var asked = 0
    private var knowing: Job? = null

    /** A profile that isn't open and its Connect, while an assistant's request for it runs ([lent]). */
    private var lent: Pair<ProfileSyncStore, QuayConnect>? = null

    /** Whether the screen is on (a screensaver counts as on); only a TV watches it. */
    private var screenOn = true

    /** Whether [ConnectPresenceService] runs, as far as Android let it start. */
    private var presence = false

    /** Commands arrive on the stream's thread; the player and activities live on the main one. */
    private val main = Handler(Looper.getMainLooper())

    /**
     * The commands [bound]'s Connect hands this device. Each runs on the main thread only while [bound] is still the
     * open profile, and acts only on a player of that profile: a command that waited through a switch does nothing.
     */
    private fun receiverFor(bound: ProfileSyncStore) = object : ConnectReceiver {
        private fun onMain(action: () -> Unit) {
            main.post { if (store === bound) action() }
        }

        private fun player() = playing?.takeIf { it.slot.profileId == bound.profileId.value }

        override fun play(request: PlaybackRequest) = onMain { open(request) }

        override fun pause() = onMain { player()?.pause() }

        override fun resume() = onMain { player()?.play() }

        override fun seek(positionSeconds: Double) =
            onMain { player()?.player?.seekTo((positionSeconds * MILLIS).toLong()) }

        override fun stop() = onMain { if (player() != null) closePlayer() }

        override fun volume(level: Double) = onMain { player()?.player?.volume = level.toFloat() }
    }

    /** Whether [playback] belongs to the open profile, whose Connect may report it. */
    private fun ofOpenProfile(playback: PhonePlayback) = playback.slot.profileId == store?.profileId?.value

    private fun open(request: PlaybackRequest) {
        val profile = store?.profileId?.value ?: return
        // Android would refuse the player from the background; leave whatever plays now alone.
        if (!canLaunchPlayer()) {
            Log.w(TAG, "Ignored a Connect play: Quay is in the background without Display over other apps")
            return
        }
        closePlayer()
        val player = playerIntent(profile, request)
        // A TV plays in its app's own window, which docks the player and goes into picture in picture with it.
        if (isTv) player.setClass(app, TvActivity::class.java).addFlags(TvActivity.PLAY_FLAGS)
        app.startActivity(player.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Opens a phone's player with [request] for [profile], which has to be the open one by then. */
    fun playerIntent(profile: String, request: PlaybackRequest): Intent = PhonePlaybackActivity.intent(
        context = app,
        slot = PlaybackSlot(profile, request.titleId, request.episodeId, request.videoId, request.trailer),
        title = request.title,
        episodeTitle = request.subtitle,
        startPositionSeconds = request.startPositionSeconds,
    )

    /** The player of [profile], while one is open: only the open profile can have one. */
    fun player(profile: ProfileSyncStore): PhonePlayback? =
        playing?.takeIf { it.slot.profileId == profile.profileId.value }

    /** Whether the open player is on this device's screen, picture in picture included. */
    fun playerInView(): Boolean = playing != null && inView()

    /** Closes the open player, if any. */
    fun closeOpenPlayer() = closePlayer()

    /** The Connect of [profile], once it is the open one or the one [lent]. On the main thread, as everything here. */
    suspend fun connectOf(profile: ProfileSyncStore): QuayConnect =
        lent?.takeIf { (store, _) -> store === profile }?.second
            ?: hostState.first { it != null && store === profile }!!.connect

    /**
     * Runs [block] with a Connect for [profile], which is lent and not open, to see and control its other devices:
     * nothing plays here for it. It is offline again when [block] ends, and what is open here goes on.
     */
    suspend fun <T> lent(profile: ProfileSyncStore, block: suspend () -> T): T {
        val connect = connectFor(profile.profileId.value, identity().copy(canPlay = false))
        lent = profile to connect
        connect.start()
        try {
            return block()
        } finally {
            connect.stop()
            lent = null
        }
    }

    /** Where else the profile with the ID [profile] can watch, or could lately. */
    fun known(profile: String): KnownWatchPlaces = KnownWatchPlaces.decode(prefs.getString("$KEY_KNOWN-$profile", null))

    private fun know(profile: String, online: List<WatchPlace>) {
        val known = known(profile)
        val seen = known.seen(online)
        if (seen != known) prefs.edit().putString("$KEY_KNOWN-$profile", seen.encode()).apply()
    }

    /** Where else [profile], open or not, can watch now; null if its server doesn't say. */
    @Suppress("TooGenericExceptionCaught") // Offline, signed out elsewhere or an odd answer: nothing is known now.
    suspend fun placesNow(profile: ProfileChoice): List<WatchPlace>? = try {
        withTimeoutOrNull(ASK_TIMEOUT) {
            app.phoneAuth.askAs(profile) { client ->
                val response = client.connect.listConnectDevices()
                if (response.success) response.body().devices else null
            }
        }?.let { watchPlaces(identity().id, it) }?.also { know(profile.id, it) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /**
     * Keeps Quay in use while [block] answers an assistant, which asks while Quay is in the background, so that sync
     * and Connect run for it and for a while after.
     */
    suspend fun <T> whileAsked(block: suspend () -> T): T = withContext(Dispatchers.Main) {
        asked++
        updateOnline()
        updateInUse()
        try {
            block()
        } finally {
            asked--
            updateOnline()
            updateInUse()
        }
    }

    fun init() {
        app.registerActivityLifecycleCallbacks(this)
        if (isTv) watchScreen()
        app.appScope.launch {
            app.phoneAuth.state.collect { auth ->
                val signedIn = (auth as? PhoneAuthState.SignedIn)?.store
                if (signedIn !== store) switchTo(signedIn)
            }
        }
    }

    /** Whether Android lets Quay open its player now: in front, or with "Display over other apps". */
    private fun canLaunchPlayer() = started > 0 || Settings.canDrawOverlays(app)

    private fun watchScreen() {
        screenOn = app.getSystemService(PowerManager::class.java).isInteractive
        val screen = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                screenOn = intent.action == Intent.ACTION_SCREEN_ON
                updatePresence()
                updateOnline()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        // Delivered on the main thread, like the activity callbacks.
        ContextCompat.registerReceiver(app, screen, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private suspend fun switchTo(next: ProfileSyncStore?) = withContext(Dispatchers.Main) {
        hostState.value?.connect?.stop()
        store = next
        hostState.value = next?.let {
            val connect = connectFor(it.profileId.value, identity())
            connect.receiver = receiverFor(it)
            ConnectHost(connect)
        }
        keepKnown(next?.profileId?.value)
        updatePresence()
        updateOnline()
    }

    /** Bound to [profile]: once another one opens or the loan ends, nothing of this Connect reaches the server. */
    private fun connectFor(profile: String, identity: ConnectIdentity) = QuayConnect(
        identity,
        ApiConnectServer { block -> app.phoneAuth.withSignedInApi(profile, block) },
        app.appScope,
        alwaysPlayHere = isTv,
        store = watchOn(profile),
    )

    /** Keeps the places [profile]'s devices offer, so one that is offline later is still known by its name. */
    private fun keepKnown(profile: String?) {
        knowing?.cancel()
        val connect = hostState.value?.connect
        if (isTv || profile == null || connect == null) return
        knowing = app.appScope.launch(Dispatchers.Main) {
            connect.devices.collect { know(profile, watchPlaces(connect.identity.id, it)) }
        }
    }

    /** Makes [playback] the player commands act on; [close] closes it, and [inView] says whether it can be seen. */
    fun bind(playback: PhonePlayback, close: () -> Unit, inView: () -> Boolean = { true }) {
        playing = playback
        closePlayer = close
        this.inView = inView
        updateOnline()
        updateInUse()
    }

    fun unbind(playback: PhonePlayback) {
        if (playing !== playback) return
        playing = null
        closePlayer = {}
        inView = { false }
        if (ofOpenProfile(playback)) hostState.value?.connect?.report(null)
        updateOnline()
        updateInUse()
    }

    /** Reports what [playback] plays; called on its player's events and every second. */
    fun report(playback: PhonePlayback) {
        if (playing !== playback || !ofOpenProfile(playback)) return
        hostState.value?.connect?.report(
            PlaybackRequest(
                playback.slot.titleId,
                playback.slot.episodeId,
                playback.slot.videoId,
                playback.title,
                playback.episode,
                trailer = playback.trailer,
            ).toConnectPlayback(playback.status, volume = playback.player.volume.toDouble()),
        )
    }

    /**
     * On a signed-in TV with its screen on, keeps Quay running in the background. Android lets the service start
     * while Quay is in front, and from the background only sometimes; a refused start leaves the TV offline until
     * Quay comes to the front.
     */
    private fun updatePresence() {
        if (!isTv) return
        if (hostState.value == null || !screenOn) {
            if (presence) ConnectPresenceService.stop(app)
            presence = false
        } else if (!presence) {
            presence = ConnectPresenceService.start(app)
        }
    }

    /**
     * A phone: online while an activity is in front, something plays or an assistant asks, offline a while after. A
     * TV: online while its screen is on and Quay is in front or kept running, offline at once otherwise.
     */
    private fun updateOnline() {
        val connect = hostState.value?.connect ?: return
        idle?.cancel()
        val inUse = started > 0 || playing != null || asked > 0
        when {
            isTv -> {
                val online = screenOn && (started > 0 || presence)
                if (!online) connect.stop()
                // Changing it reconnects a running stream, so it's set after a stop and before a start.
                connect.canPlay(canLaunchPlayer())
                if (online) connect.start()
            }

            inUse -> connect.start()

            else -> idle = app.appScope.launch(Dispatchers.Main) {
                delay(OFFLINE_AFTER)
                connect.stop()
            }
        }
    }

    /** The device [profile] last watched on from this phone, kept beside its Connect ID: each profile has its own. */
    private fun watchOn(profile: String) = object : ConnectDeviceStore {
        override fun load(): String? = prefs.getString("$KEY_WATCH_ON-$profile", null)

        override fun save(deviceId: String) = prefs.edit().putString("$KEY_WATCH_ON-$profile", deviceId).apply()
    }

    private val prefs get() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** What this device is to the others, whichever profile it is. */
    fun identity(): ConnectIdentity {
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
        updatePresence()
        updateOnline()
        updateInUse()
    }

    override fun onActivityStopped(activity: Activity) {
        started = (started - 1).coerceAtLeast(0)
        updateOnline()
        updateInUse()
    }

    private fun updateInUse() {
        inUseState.value = isTv || started > 0 || playing != null || asked > 0
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private companion object {
        const val TAG = "QuayConnect"
        const val PREFS = "quay_connect"
        const val KEY_DEVICE = "device_id"
        const val KEY_WATCH_ON = "watch_on"
        const val KEY_KNOWN = "known_places"
        const val MILLIS = 1_000.0
        val OFFLINE_AFTER = 60.seconds
        val ASK_TIMEOUT = 5.seconds
    }
}
