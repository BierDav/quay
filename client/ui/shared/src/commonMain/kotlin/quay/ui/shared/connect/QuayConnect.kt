package quay.ui.shared.connect

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import quay.api.connect.ConnectEvent
import quay.api.connect.ConnectIdentity
import quay.api.connect.ConnectStreamException
import quay.api.connect.ConnectVideoProcessing
import quay.api.generated.models.ConnectCommand
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.ConnectMedia
import quay.api.generated.models.ConnectPlayback
import quay.api.generated.models.ReportReceiversInputBody
import quay.api.generated.models.SendConnectCommandInputBody
import quay.player.PlaybackStatus
import quay.ui.shared.PlaybackRequest
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How this app carries out commands from other devices: [play] opens the player at a position, the rest act on
 * the player that is open (and do nothing while none is).
 */
interface ConnectReceiver {
    fun play(request: PlaybackRequest)
    fun pause()
    fun resume()
    fun seek(positionSeconds: Double)
    fun stop()

    /** Sets the open player's volume, 0 to 1; a receiver without one leaves it alone. */
    fun volume(level: Double) {}
}

/** Another device's playback as the controls show it: [positionSeconds] advances on its own while it plays. */
data class RemotePlayback(val device: ConnectDevice, val playback: ConnectPlayback, val positionSeconds: Double) {
    val paused: Boolean get() = playback.paused
    val durationSeconds: Double get() = playback.durationSeconds
}

/**
 * Where this install keeps the device it last watched on or picked, so the choice outlives the app: Android's
 * shared preferences, the Mac's Java preferences or the browser's `localStorage`, beside Connect's device ID.
 */
interface ConnectDeviceStore {
    fun load(): String?

    fun save(deviceId: String)
}

/** Keeps the choice in memory only; for tests and previews. */
class InMemoryConnectDeviceStore(private var deviceId: String? = null) : ConnectDeviceStore {
    override fun load(): String? = deviceId

    override fun save(deviceId: String) {
        this.deviceId = deviceId
    }
}

/**
 * This app's side of Quay Connect: keeps the device online and the list of the profile's devices current,
 * reports what plays here, carries out commands sent to this device ([receiver]), and sends commands to others.
 *
 * Like Spotify Connect, playback goes to the [selected] device: the one playing elsewhere, else the one this app
 * last watched on or picked ([remembered], kept in [store]), else this one.
 */
class QuayConnect(
    val identity: ConnectIdentity,
    private val server: ConnectServer,
    private val scope: CoroutineScope,
    private val time: TimeSource = TimeSource.Monotonic,
    /** Whether [play] always plays here: a TV is the screen in front of whoever presses Play. */
    private val alwaysPlayHere: Boolean = false,
    private val store: ConnectDeviceStore = InMemoryConnectDeviceStore(),
) {
    private val devicesState = MutableStateFlow<List<ConnectDevice>>(emptyList())
    private val processingState = MutableStateFlow<List<ConnectVideoProcessing>>(emptyList())

    /** Online-only processing and availability for unfinished videos. */
    val processing: StateFlow<List<ConnectVideoProcessing>> = processingState.asStateFlow()
    private val onlineState = MutableStateFlow(false)
    private val waitingForPlaybackState = MutableStateFlow(false)
    private val errorState = MutableStateFlow<String?>(null)

    /** The profile's online devices, this one included, the active one first. */
    val devices: StateFlow<List<ConnectDevice>> = devicesState.asStateFlow()

    /** Whether this device's stream is open. */
    val online: StateFlow<Boolean> = onlineState.asStateFlow()

    /** Local playback is continuing privately while another device owns the active session. */
    val waitingForPlayback: StateFlow<Boolean> = waitingForPlaybackState.asStateFlow()

    /** The last command that failed, for a moment's notice; [clearError] dismisses it. */
    val error: StateFlow<String?> = errorState.asStateFlow()

    private val rememberedState = MutableStateFlow(store.load())

    /** The device this app last watched on or picked, whether or not it is online now. */
    val remembered: StateFlow<String?> = rememberedState.asStateFlow()

    private val castingHereState = MutableStateFlow(false)

    /** Carries out commands for this device; the app sets it while it can play. */
    var receiver: ConnectReceiver? = null

    /** Casts for another device's pick ([ConnectCastTargets.castTo]); set while the bar is composed ([CastWatch]). */
    @Volatile
    var cast: ConnectCastTargets? = null

    /** The receivers this device last offered the others ([shareReceivers]), told again on every new stream. */
    @Volatile
    private var sharedReceivers: ReportReceiversInputBody? = null
    private val receiverReports = Channel<ReportReceiversInputBody>(Channel.CONFLATED)

    /** When each device's current report arrived here, so positions advance from there. */
    private val arrivals = mutableMapOf<String, Pair<kotlin.time.Instant, TimeMark>>()

    /** Optimistic state for a device just commanded, until its next report. */
    private val pending = MutableStateFlow<Map<String, Pending>>(emptyMap())

    /** Playback just moved to another device, shown there until it reports its own; see [handedOff]. */
    @Volatile
    private var handoff: Handoff? = null

    private val reports = Channel<ConnectPlayback?>(Channel.CONFLATED)
    private var latestLocal: ConnectPlayback? = null
    private var lastSent: Sent? = null

    /** What this device tells the server it is; only whether it can play changes, see [canPlay]. */
    @Volatile
    private var streamIdentity = identity

    /** Counts the streams opened, so a report the server got over an older one doesn't count for this one. */
    @Volatile
    private var stream = 0
    private var job: Job? = null

    /** Starts keeping this device online, reconnecting with a growing pause whenever the stream drops. */
    fun start() {
        if (job != null) return
        job = scope.launch {
            launch { sendReports() }
            launch { sendReceivers() }
            var backoff = INITIAL_BACKOFF
            while (isActive) {
                try {
                    server.stream(streamIdentity) { event ->
                        backoff = INITIAL_BACKOFF
                        handle(event)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (refused: ConnectStreamException) {
                    // Signed out or not allowed: trying again soon would not help.
                    if (refused.status == UNAUTHORIZED) backoff = MAX_BACKOFF
                } catch (_: Exception) {
                    // Offline or the server restarted: reconnect below.
                }
                onlineState.value = false
                devicesState.value = emptyList()
                processingState.value = emptyList()
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF)
            }
        }
    }

    /**
     * Whether this device can start playback now, e.g. false for a TV in the background that Android won't let open
     * its player. A change reconnects the stream, which is how the server learns it.
     */
    fun canPlay(value: Boolean) {
        if (streamIdentity.canPlay == value) return
        streamIdentity = identity.copy(canPlay = value)
        if (job != null) {
            job?.cancel()
            job = null
            start()
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        onlineState.value = false
        devicesState.value = emptyList()
        processingState.value = emptyList()
    }

    private suspend fun handle(event: ConnectEvent) {
        when (event) {
            ConnectEvent.Online -> {
                stream++
                waitingForPlaybackState.value = latestLocal != null
                onlineState.value = true
                latestLocal?.let { reports.send(it) }
                sharedReceivers?.let { receiverReports.send(it) }
            }

            is ConnectEvent.Devices -> updateDevices(event.devices)

            is ConnectEvent.Processing -> processingState.value = event.videos

            is ConnectEvent.Command -> apply(event.command)
        }
    }

    private fun updateDevices(devices: List<ConnectDevice>) {
        val now = time.markNow()
        val seen = devices.associate { it.id to it.updatedAt }
        arrivals.keys.retainAll(seen.keys)
        for (device in devices) {
            val known = arrivals[device.id]
            if (known == null || known.first != device.updatedAt) arrivals[device.id] = device.updatedAt to now
        }
        // A command shows until the device's state reflects it: a report sent before the command arrived there
        // (or while it seeks) would otherwise flick the controls back for a moment.
        devicesState.value = devices
        if (waitingForPlaybackState.value && devices.none { it.id != identity.id && it.playback != null }) {
            latestLocal?.let { reports.trySend(it) }
        }
        prunePending()
        // The device reported what it plays now, or left: its own state speaks for it from here.
        handoff?.let { moved -> if (devices.none { it.id == moved.to && it.playback == null }) handoff = null }
    }

    private fun apply(command: ConnectCommand) {
        val target = receiver ?: return
        when (command.action) {
            ConnectCommand.Action.PLAY -> command.media?.let { target.play(it.toRequest(command.positionSeconds)) }
            ConnectCommand.Action.PAUSE -> target.pause()
            ConnectCommand.Action.RESUME -> target.resume()
            ConnectCommand.Action.SEEK -> command.positionSeconds?.let(target::seek)
            ConnectCommand.Action.STOP -> target.stop()
            ConnectCommand.Action.CAST -> castFor(command, target)
            ConnectCommand.Action.PAIR -> command.receiverId?.let { cast?.pair(it, command.code) }
            ConnectCommand.Action.VOLUME -> command.volume?.let { target.volume(it.coerceIn(0.0, 1.0)) }
        }
    }

    /** Casts to the command's receiver, and plays its media here when the receiver is reached through this player. */
    private fun castFor(command: ConnectCommand, target: ConnectReceiver) {
        val id = command.receiverId ?: return
        val next = command.media?.toRequest(command.positionSeconds)
        // Connects first, so the player that opens for [next] goes on to the receiver.
        if (cast?.cast(id, next, command.from) == CastOutcome.PlayHere) next?.let(target::play)
    }

    /**
     * The device the Connect bar shows and [play] plays on: the one playing elsewhere ([nowPlaying]); else this one
     * while it casts ([castingHere]); else the [remembered] one while it is online and can play; else this one,
     * without forgetting the remembered one, which is selected again once it is back. Null while this device is not
     * in the list (offline).
     */
    fun selected(): ConnectDevice? {
        if (!onlineState.value || waitingForPlaybackState.value) return null
        val devices = devicesState.value
        return nowPlaying()?.device?.takeIf { it.canPlay }
            ?: devices.firstOrNull { it.id == identity.id }?.takeIf { castingHereState.value }
            ?: devices.firstOrNull { it.id == rememberedState.value && it.canPlay }
            ?: devices.firstOrNull { it.id == identity.id }
    }

    /**
     * Plays [request] on the [selected] device, which it remembers; this device's own plays, YouTube trailers
     * (which only this app can open) and a send that fails go to [playHere].
     */
    fun play(request: PlaybackRequest, playHere: (PlaybackRequest) -> Unit) {
        val target = selected().takeUnless { alwaysPlayHere || request.trailer }
        if (target == null || target.id == identity.id) {
            playHere(request)
            return
        }
        remember(target)
        scope.launch {
            val sent = attempt { sendPlay(target, request) }
            if (!sent) playHere(request)
        }
    }

    /**
     * Plays [request] on [device], or on [receiverId] through it, which it remembers as [play] does. Returns once the
     * device was sent it, which is not yet playing ([awaitStart]), and never plays here instead: [ConnectException] or
     * what the network threw says that it didn't reach the device.
     */
    suspend fun playOn(device: ConnectDevice, receiverId: String?, request: PlaybackRequest) {
        if (receiverId == null) {
            sendPlay(device, request)
        } else {
            sendCast(device, receiverId, request.toMedia(), request.startPositionSeconds)
        }
        remember(device)
    }

    /**
     * Moves [playing], here or elsewhere, to [device], or to [receiverId] through it, as [activate] and [castVia] do
     * for the bar. Returns and fails as [playOn].
     */
    suspend fun move(playing: RemotePlayback, device: ConnectDevice, receiverId: String?) {
        if (receiverId == null) {
            server.transfer(playing.device.id, device.id)
        } else {
            // What the device plays itself it only routes there, without restarting it.
            val sent = playing.takeIf { it.device.id != device.id }
            sendCast(device, receiverId, sent?.playback?.toMedia(), sent?.positionSeconds)
        }
        remember(device)
        handOff(playing, device)
    }

    /** Sends [device] the command [action] for what it plays; fails as [playOn]. The controls use [pause] and so on. */
    suspend fun control(
        device: ConnectDevice,
        action: SendConnectCommandInputBody.Action,
        positionSeconds: Double? = null,
    ) = server.send(
        device.id,
        SendConnectCommandInputBody(action = action, from = identity.id, positionSeconds = positionSeconds),
    )

    private suspend fun sendPlay(device: ConnectDevice, request: PlaybackRequest) = server.send(
        device.id,
        SendConnectCommandInputBody(
            action = SendConnectCommandInputBody.Action.PLAY,
            from = identity.id,
            media = request.toMedia(),
            positionSeconds = request.startPositionSeconds,
        ),
    )

    private suspend fun sendCast(
        device: ConnectDevice,
        receiverId: String,
        media: ConnectMedia?,
        positionSeconds: Double?,
    ) = server.send(
        device.id,
        SendConnectCommandInputBody(
            action = SendConnectCommandInputBody.Action.CAST,
            from = identity.id,
            receiverId = receiverId,
            media = media,
            positionSeconds = positionSeconds,
        ),
    )

    /** Reports what plays here now; null when nothing does. Cheap to call on every change. */
    fun report(playback: ConnectPlayback?) {
        latestLocal = playback
        if (playback == null) waitingForPlaybackState.value = false
        reports.trySend(playback)
    }

    private suspend fun sendReports() {
        for (playback in reports) {
            val current = stream
            if (!onlineState.value || !reportIsDue(playback)) continue
            var claimed = true
            val sent = attempt(quiet = true) {
                if (waitingForPlaybackState.value && playback != null) {
                    claimed = server.claim(identity.id, playback)
                } else {
                    server.report(identity.id, playback)
                }
            }
            if (sent && claimed && current == stream) {
                if (playback != null) waitingForPlaybackState.value = false
                lastSent = Sent(playback, time.markNow(), current)
            }
        }
    }

    private fun reportIsDue(playback: ConnectPlayback?): Boolean {
        val previous = lastSent ?: return true
        return previous.stream != stream || playback == null || previous.playback?.differs(playback) != false ||
            previous.at.elapsedNow() >= REPORT_INTERVAL ||
            kotlin.math.abs(previous.expected() - playback.positionSeconds) > SEEK_SLACK_SECONDS
    }

    fun pause(device: ConnectDevice) = command(device, SendConnectCommandInputBody.Action.PAUSE, paused = true)

    fun resume(device: ConnectDevice) = command(device, SendConnectCommandInputBody.Action.RESUME, paused = false)

    fun seek(device: ConnectDevice, positionSeconds: Double) =
        command(device, SendConnectCommandInputBody.Action.SEEK, position = positionSeconds.coerceAtLeast(0.0))

    fun stop(device: ConnectDevice) = command(device, SendConnectCommandInputBody.Action.STOP)

    private val volumes = MutableStateFlow<Map<String, Pair<Double, TimeMark>>>(emptyMap())
    private val volumeSends = mutableMapOf<String, Job>()

    /**
     * Sets [device]'s volume to [level], 0 to 1. A slider calls it on every step: the level shows at once
     * ([volumeOf]), and only the latest of a quick run of steps goes out.
     */
    fun setVolume(device: ConnectDevice, level: Double) {
        val clamped = level.coerceIn(0.0, 1.0)
        volumes.update { it + (device.id to (clamped to time.markNow())) }
        volumeSends.remove(device.id)?.cancel()
        volumeSends[device.id] = scope.launch {
            delay(VOLUME_SETTLE)
            attempt {
                server.send(
                    device.id,
                    SendConnectCommandInputBody(
                        action = SendConnectCommandInputBody.Action.VOLUME,
                        from = identity.id,
                        volume = clamped,
                    ),
                )
            }
        }
    }

    /**
     * [device]'s volume as the controls show it: what was just set here until the device had time to report it,
     * else what it reported; null when it reports none.
     */
    fun volumeOf(device: ConnectDevice): Double? {
        // None while the device reports none (a TV over AirPlay), whatever was set here a moment before.
        val reported = device.playback?.volume ?: return null
        return volumes.value[device.id]?.takeIf { it.second.elapsedNow() < PENDING_HOLD }?.first ?: reported
    }

    /** The volumes set here lately, for the controls to recompose when one changes. */
    val pendingVolumes: StateFlow<Map<String, Pair<Double, TimeMark>>> get() = volumes

    /**
     * Picks [device] in the bar: while something plays elsewhere or here, it moves there ([activate]); otherwise
     * the device is only selected for the next play, and nothing is sent.
     */
    fun pick(device: ConnectDevice) {
        val moving = nowPlaying() != null || latestLocal != null
        if (moving && !device.active) activate(device) else remember(device)
    }

    /**
     * Casts to [receiverId], which only [device] reaches, through it: what plays, here or elsewhere, moves to the
     * receiver at the same position, and [device] is the one to watch on from now on. With nothing playing, [device]
     * only connects to the receiver, and what plays next on it starts there. What [device] plays itself is not sent
     * again: it only routes its own player there, without restarting it.
     */
    fun castVia(device: ConnectDevice, receiverId: String) {
        val moving = (nowPlaying() ?: playingHere())?.takeIf { it.device.id != device.id }
        remember(device)
        handOff(moving, device)
        scope.launch {
            val sent = attempt {
                sendCast(device, receiverId, moving?.playback?.toMedia(), moving?.positionSeconds)
            }
            if (!sent) handoff = null
        }
    }

    /**
     * Sends [device] the [code] its receiver [receiverId] shows, which it waits for ([ConnectDevice.pairing]) before
     * it casts there for this device; null gives up.
     */
    fun pair(device: ConnectDevice, receiverId: String, code: String?) {
        scope.launch {
            attempt {
                server.send(
                    device.id,
                    SendConnectCommandInputBody(
                        action = SendConnectCommandInputBody.Action.PAIR,
                        from = identity.id,
                        receiverId = receiverId,
                        code = code,
                    ),
                )
            }
        }
    }

    /** Offers the others what this device can cast to ([ConnectCastTargets.shared]); only changes are sent. */
    fun shareReceivers(shared: SharedReceivers) {
        val body = ReportReceiversInputBody(
            receivers = shared.receivers,
            casting = shared.casting,
            pairing = shared.pairing,
        )
        if (body == sharedReceivers) return
        sharedReceivers = body
        receiverReports.trySend(body)
    }

    private suspend fun sendReceivers() {
        for (body in receiverReports) {
            // Offline it waits for the next stream, which sends it again.
            if (onlineState.value) attempt(quiet = true) { server.receivers(identity.id, body) }
        }
    }

    /**
     * Whether this device casts to a receiver outside Quay Connect (a Chromecast, say). While it does it is the one to
     * watch on, ahead of the [remembered] one, so what plays next starts here and goes on to the receiver. It is not
     * remembered: once casting stops, the remembered one is again.
     */
    val castingHere: StateFlow<Boolean> get() = castingHereState.asStateFlow()

    fun casting(here: Boolean) {
        castingHereState.value = here
    }

    /**
     * Makes [device] the active one and the one to watch on; what plays elsewhere, or here, moves there at the same
     * position.
     */
    fun activate(device: ConnectDevice) {
        remember(device)
        handOff(nowPlaying() ?: playingHere(), device)
        scope.launch { if (!attempt { server.activate(device.id) }) handoff = null }
    }

    /** What this device's own player plays, as the list names this device; null when nothing does. */
    fun playingHere(): RemotePlayback? {
        val local = latestLocal ?: return null
        val here = devicesState.value.firstOrNull { it.id == identity.id } ?: return null
        return RemotePlayback(here, local, local.positionSeconds)
    }

    private fun remember(device: ConnectDevice) {
        if (rememberedState.value == device.id) return
        rememberedState.value = device.id
        store.save(device.id)
    }

    /** Moves what [from] plays to [to]: [to] carries on where [from] stands, then [from] stops. */
    fun transfer(from: ConnectDevice, to: ConnectDevice) {
        handOff(remoteOf(from), to)
        scope.launch { if (!attempt { server.transfer(from.id, to.id) }) handoff = null }
    }

    /**
     * Notes that [moving] goes to [to]. The server makes [to] active at once, but [to] reports what it plays only
     * once its player has started; until then [to] shows [moving] carrying on, so the bar stays and names it
     * instead of leaving for that moment. Nothing to note for this device, whose own player takes over.
     */
    private fun handOff(moving: RemotePlayback?, to: ConnectDevice) {
        handoff = moving?.takeIf { to.id != identity.id && it.device.id != to.id }?.let {
            Handoff(to.id, it.playback.copy(positionSeconds = it.positionSeconds), time.markNow())
        }
    }

    /** What [device] was just handed and has not reported yet, advanced to this moment; null otherwise. */
    private fun handedOff(device: ConnectDevice): RemotePlayback? {
        val moved = handoff?.takeIf { it.to == device.id && it.at.elapsedNow() < HANDOFF_HOLD } ?: return null
        val playback = moved.playback
        val position = playback.positionSeconds + if (playback.paused) 0.0 else moved.at.elapsedNow().seconds()
        return RemotePlayback(device, playback, position.clampTo(playback))
    }

    fun clearError() {
        errorState.value = null
    }

    private fun command(
        device: ConnectDevice,
        action: SendConnectCommandInputBody.Action,
        paused: Boolean? = null,
        position: Double? = null,
    ) {
        if (paused != null || position != null) {
            val current = remoteOf(device)
            pending.value += device.id to Pending(
                since = device.updatedAt,
                videoId = device.playback?.videoId,
                paused = paused ?: current?.paused ?: false,
                position = position ?: current?.positionSeconds ?: 0.0,
                at = time.markNow(),
            )
            // Past its hold it gives way even if the device never reports again.
            scope.launch {
                delay(PENDING_HOLD)
                prunePending()
            }
        }
        scope.launch {
            val sent = attempt { control(device, action, position) }
            if (!sent) pending.value -= device.id
        }
    }

    /** What [device] plays now as the controls show it, with the position advanced to this moment. */
    fun remoteOf(device: ConnectDevice): RemotePlayback? {
        val playback = device.playback ?: return handedOff(device)
        pending.value[device.id]?.takeIf { it.holds(device) }?.let { optimistic ->
            val position = optimistic.position + if (optimistic.paused) 0.0 else optimistic.at.elapsedNow().seconds()
            return RemotePlayback(device, playback.copy(paused = optimistic.paused), position.clampTo(playback))
        }
        val arrived = arrivals[device.id]?.second
        val elapsed = if (playback.paused || arrived == null) 0.0 else arrived.elapsedNow().seconds()
        return RemotePlayback(device, playback, (playback.positionSeconds + elapsed).clampTo(playback))
    }

    /** The playback the mini player controls: the active device's, when that is another device that plays. */
    fun nowPlaying(): RemotePlayback? = devicesState.value
        .takeIf { onlineState.value && !waitingForPlaybackState.value }.orEmpty()
        .firstOrNull { it.active && it.id != identity.id }
        ?.let(::remoteOf)

    /** Drops the optimistic states that no longer hold for their device. */
    private fun prunePending() {
        val byId = devicesState.value.associateBy { it.id }
        pending.update { all -> all.filter { (id, p) -> byId[id]?.let(p::holds) == true } }
    }

    /** Whether [pending] changes are waiting; the UI reads it to recompose when they do. */
    val optimistic: StateFlow<Map<String, Pending>> get() = pending

    @Suppress("TooGenericExceptionCaught") // Any failure of a Connect call is a notice, never a crash.
    private suspend fun attempt(quiet: Boolean = false, block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        if (!quiet) errorState.value = e.message ?: "Quay Connect could not reach that device."
        false
    }

    /**
     * A command's expected effect on a device, shown until the device reports a state that matches it, for at most
     * [PENDING_HOLD], and only while the device plays the same video ([videoId]) it was sent for.
     */
    data class Pending(
        val since: kotlin.time.Instant,
        val videoId: String?,
        val paused: Boolean,
        val position: Double,
        val at: TimeMark,
    ) {
        /** Where the command expects the device to stand now. */
        fun expected(): Double = position + if (paused) 0.0 else at.elapsedNow().seconds()

        /** Whether this should still show over what [device] reports. */
        fun holds(device: ConnectDevice): Boolean {
            val reported = device.playback ?: return false
            if (at.elapsedNow() >= PENDING_HOLD || reported.videoId != videoId) return false
            // No report since the command: keep it. A report that already shows it: the device's word wins.
            val matches = reported.paused == paused &&
                kotlin.math.abs(reported.positionSeconds - expected()) <= SEEK_SLACK_SECONDS
            return device.updatedAt == since || !matches
        }
    }

    /** Playback handed [to] a device [at] a moment, as it stood then. */
    private class Handoff(val to: String, val playback: ConnectPlayback, val at: TimeMark)

    private data class Sent(val playback: ConnectPlayback?, val at: TimeMark, val stream: Int) {
        /** Where the last report expects playback to stand now. */
        fun expected(): Double {
            val p = playback ?: return 0.0
            return p.positionSeconds + if (p.paused) 0.0 else at.elapsedNow().seconds()
        }
    }

    private companion object {
        val INITIAL_BACKOFF: Duration = 1.seconds
        val MAX_BACKOFF: Duration = 30.seconds
        val REPORT_INTERVAL: Duration = 5.seconds
        const val SEEK_SLACK_SECONDS = 3.0
        val PENDING_HOLD: Duration = 5.seconds

        /** How long a volume slider rests before its level goes out. */
        val VOLUME_SETTLE: Duration = 80.milliseconds

        /** How long a device may take to start what was handed to it before the bar lets it go. */
        val HANDOFF_HOLD: Duration = 15.seconds
        const val UNAUTHORIZED = 401

        fun Duration.seconds(): Double = inWholeMilliseconds / 1_000.0

        fun Double.clampTo(playback: ConnectPlayback): Double =
            if (playback.durationSeconds > 0) coerceIn(0.0, playback.durationSeconds) else coerceAtLeast(0.0)
    }
}

/** Whether [other] is a different title, video, pause state or volume, or nothing at all. */
private fun ConnectPlayback.differs(other: ConnectPlayback?): Boolean = other == null ||
    other.videoId != videoId || other.paused != paused || other.titleId != titleId || other.volume != volume

private fun ConnectPlayback.toMedia() = ConnectMedia(
    titleId = titleId,
    videoId = videoId,
    title = title,
    episodeId = episodeId,
    subtitle = subtitle,
)

private fun PlaybackRequest.toMedia() = ConnectMedia(
    titleId = titleId,
    videoId = videoId,
    title = title,
    episodeId = episodeId,
    subtitle = subtitle,
)

private fun ConnectMedia.toRequest(position: Double?) = PlaybackRequest(
    titleId = titleId,
    episodeId = episodeId,
    videoId = videoId,
    title = title,
    subtitle = subtitle,
    startPositionSeconds = position,
)

/**
 * What plays here, as Connect reports it, from the player's shared [status]. Anything but [PlaybackStatus.playing]
 * counts as paused: a player that loads or stalls must not have other devices run the clock ahead of it.
 */
fun PlaybackRequest.toConnectPlayback(status: PlaybackStatus, volume: Double? = null): ConnectPlayback? = if (trailer) {
    null
} else {
    ConnectPlayback(
        durationSeconds = status.durationMs / MILLIS_PER_SECOND,
        paused = !status.playing,
        positionSeconds = status.positionMs / MILLIS_PER_SECOND,
        title = title,
        titleId = titleId,
        videoId = videoId,
        episodeId = episodeId,
        subtitle = subtitle,
        volume = volume?.coerceIn(0.0, 1.0),
    )
}

/** Keeps a session's identity polite to the server: a short, trimmed name. */
fun connectDeviceName(name: String): String = name.trim().take(MAX_NAME).ifEmpty { "Quay" }

private const val MAX_NAME = 80

private const val MILLIS_PER_SECOND = 1_000.0

/** How long a notice about a failed command stays. */
val ConnectErrorDuration: Duration = 4_000.milliseconds
