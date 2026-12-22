package quay.desktop.cast

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import quay.api.generated.models.ConnectCastReceiver
import quay.api.generated.models.ConnectPairing
import quay.api.generated.models.ConnectPlayback
import quay.desktop.airplay.AirPlayPairingRequired
import quay.desktop.airplay.AirPlayReceiver
import quay.desktop.airplay.AirPlayStatus
import quay.desktop.airplay.AirPlayWrongPin
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.connect.CastOutcome
import quay.ui.shared.connect.ConnectReceiver
import quay.ui.shared.connect.SharedReceivers
import java.io.Closeable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Casts to the AirPlay TVs on this Mac's network, each by its name, for the Mac itself and for the profile's other
 * devices: Quay speaks AirPlay itself here, since macOS names AirPlay receivers to no app of its own (see
 * [quay.desktop.pip.MacAirPlayTargets]).
 *
 * The TVs it finds ([Watch], while the Connect bar is composed) are listed in the Mac's own bar and offered through
 * Quay Connect ([shared]). A pick, here or on another device, arrives as a cast ([cast]): the Mac connects to the TV
 * and plays there what that device sent, or what the Mac played itself, from where it stood; with nothing to play
 * yet, what plays next on this Mac goes there. The TV fetches the stream itself, so nothing plays on the Mac
 * meanwhile; Connect's commands for the Mac act on the TV ([receiver]), and the Mac reports what the TV plays
 * ([report]).
 *
 * The first time, a TV shows a code before it lets the Mac play: the device that picked it ([ConnectPairing.for])
 * asks its user for that code, which comes back here ([pair]). The TV keeps the Mac paired from then on.
 */
@Stable
internal class AirPlayRelay(
    private val selfId: String,
    private val link: AirPlayConnector,
    /** A stream for a video that the TV can fetch itself, its token in its URL, and where the profile left off. */
    private val stream: suspend (videoId: String) -> RelayStream,
    /** Saves how far the TV got with a video, as the Mac's own player does while it plays. */
    private val saveProgress: suspend (PlaybackRequest, AirPlayStatus) -> Unit = { _, _ -> },
    /** Tells Connect what plays on the TV now, as what this Mac plays; null when nothing does any more. */
    private val report: (ConnectPlayback?) -> Unit,
    /** What this Mac's own player plays, from where it stands, which it closes for the TV to go on; null if none. */
    private val takeOver: () -> PlaybackRequest? = { null },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val statusInterval: Duration = STATUS_INTERVAL,
    private val pairingTimeout: Duration = PAIRING_TIMEOUT,
) {
    /** The TVs found on the network, by what Connect calls them ([ConnectCastReceiver.id], their AirPlay device ID). */
    var receivers by mutableStateOf<List<AirPlayReceiver>>(emptyList())
        private set

    /** The TV the Mac is connected to, which what plays next goes to; null while none. */
    var target by mutableStateOf<AirPlayReceiver?>(null)
        private set

    /** What the TV plays, as Connect named it; null while nothing does. */
    var playing by mutableStateOf<PlaybackRequest?>(null)
        private set

    /** The TV that waits for the code it shows, and who is asked for it; null while none does. */
    var pairing by mutableStateOf<ConnectPairing?>(null)
        private set

    private val codes = Channel<String?>(Channel.CONFLATED)
    private val commands = Channel<suspend (AirPlayLink) -> Unit>(Channel.UNLIMITED)
    private val lock = Mutex()
    private var connection: AirPlayLink? = null
    private var castJob: Job? = null
    private var statusJob: Job? = null

    init {
        scope.launch {
            for (action in commands) {
                val connected = lock.withLock { connection } ?: continue
                runCatching { action(connected) }
            }
        }
    }

    /** Looks for TVs while composed, every so often: one mDNS question each time, which costs next to nothing. */
    @Composable
    fun Watch() {
        LaunchedEffect(this) {
            while (isActive) {
                refresh()
                delay(BROWSE_INTERVAL)
            }
        }
    }

    /** Looks for the TVs on the network once: those that play video, but not this Mac's own receiver. */
    suspend fun refresh() {
        val found = runCatching { link.browse() }.getOrNull() ?: return
        receivers = keepTarget(found.filter { it.playsVideo && !link.isThisMac(it) })
    }

    /** [found], plus the TV the Mac is connected to should it miss a round: the others may still send it commands. */
    private fun keepTarget(found: List<AirPlayReceiver>): List<AirPlayReceiver> {
        val connected = target ?: return found
        return if (found.any { it.id == connected.id }) found else found + connected
    }

    /** What Connect offers the profile's other devices. */
    fun shared(): SharedReceivers = SharedReceivers(
        receivers = receivers.map { receiver ->
            ConnectCastReceiver(
                id = receiver.id,
                kind = ConnectCastReceiver.Kind.AIRPLAY,
                name = receiver.name.take(MAX_NAME),
            )
        },
        casting = target?.id,
        pairing = pairing,
    )

    /**
     * Casts to the TV [receiverId] for the device [from]: [next], or else what this Mac plays, goes there; with neither
     * the Mac connects and waits for what plays next. Picking the TV it plays on already changes nothing.
     */
    fun cast(receiverId: String, next: PlaybackRequest?, from: String?): CastOutcome {
        val receiver = receivers.firstOrNull { it.id == receiverId } ?: return CastOutcome.Refused
        if (target?.id == receiverId) {
            // Connected already: only something new to play changes anything.
            (next ?: takeOver())?.let(::play)
            return CastOutcome.Handled
        }
        val previous = castJob
        castJob = scope.launch {
            previous?.cancelAndJoinQuietly()
            val connected = connect(receiver, asker = from ?: selfId) ?: return@launch
            var handedOver = false
            try {
                lock.withLock {
                    // The TV before lets go of what it played, as a stop would have it.
                    runCatching { connection?.stop() }
                    closeLocked()
                    connection = connected
                    target = receiver
                    handedOver = true
                }
            } finally {
                // Stopped before it was the relay's to close: it closes here.
                if (!handedOver) runCatching { connected.close() }
            }
            // The Mac's own player goes on until the TV is ready for it, so a TV that can't be reached or a code given
            // up costs nothing of what it plays.
            (next ?: takeOver())?.let { start(it) }
        }
        return CastOutcome.Handled
    }

    /** The code [receiverId] shows, entered on the device that picked it; null gives up. */
    fun pair(receiverId: String, code: String?) {
        if (pairing?.receiverId == receiverId) codes.trySend(code)
    }

    /** Whether Connect's commands for this Mac go to the TV: it is connected to one. */
    val active: Boolean get() = target != null

    /** Whether the Mac still connects to a TV it was asked to cast to, maybe waiting for its code. */
    private val connecting: Boolean get() = castJob?.isActive == true && target == null

    /**
     * Plays [request] on the TV the Mac is connected to, as a play command for this Mac does while it is: in turn with
     * the commands before and after it.
     */
    fun play(request: PlaybackRequest) = command { start(request) }

    fun pause() = command { it.pause() }

    fun resume() = command { it.resume() }

    fun seek(positionSeconds: Double) = command { it.seek(positionSeconds.coerceAtLeast(0.0)) }

    /** Gives up what the Mac casts, or is about to, for good: it stops on the TV, and the relay does nothing more. */
    fun close() {
        castJob?.cancel()
        scope.launch {
            castJob?.cancelAndJoinQuietly()
            lock.withLock {
                runCatching { connection?.stop() }
                closeLocked()
            }
        }.invokeOnCompletion { scope.cancel() }
    }

    /** Stops what plays on the TV and lets it go: what plays next plays on the Mac again. */
    fun stop() {
        castJob?.cancel()
        scope.launch {
            lock.withLock {
                runCatching { connection?.stop() }
                closeLocked()
            }
            report(null)
        }
    }

    /** Connect's commands for this Mac: to the TV while it is connected to one ([active]), else to [local]. */
    fun receiver(local: ConnectReceiver): ConnectReceiver = object : ConnectReceiver {
        override fun play(request: PlaybackRequest) =
            if (active) this@AirPlayRelay.play(request) else local.play(request)

        override fun pause() = if (active) this@AirPlayRelay.pause() else local.pause()

        override fun resume() = if (active) this@AirPlayRelay.resume() else local.resume()

        override fun seek(positionSeconds: Double) =
            if (active) this@AirPlayRelay.seek(positionSeconds) else local.seek(positionSeconds)

        // A stop while the Mac still connects to a TV gives that up, rather than start it after.
        override fun stop() = if (active || connecting) this@AirPlayRelay.stop() else local.stop()

        // The TV keeps its own volume, on its own remote.
        override fun volume(level: Double) = if (active) Unit else local.volume(level)
    }

    /**
     * Connects to [receiver]; the first time it asks [asker] for the code the TV shows, and tries the codes that come
     * back until one is right. Null when the TV is unreachable, or nobody gave the code in time.
     */
    private suspend fun connect(receiver: AirPlayReceiver, asker: String): AirPlayLink? {
        repeat(MAX_PAIRINGS) {
            try {
                return link.open(receiver)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: AirPlayPairingRequired) {
                if (!pairWithCode(receiver, asker)) return null
            } catch (_: Exception) {
                return null
            }
        }
        return null
    }

    /** Has [receiver] show its code and tries the codes [asker] sends until one is right; false if it gave up. */
    private suspend fun pairWithCode(receiver: AirPlayReceiver, asker: String): Boolean {
        while (codes.tryReceive().isSuccess) Unit
        val pin = link.pin(receiver)
        try {
            pin.start()
            var waiting = ConnectPairing(receiverId = receiver.id, `for` = asker, attempt = 1L)
            pairing = waiting
            while (true) {
                val code = withTimeoutOrNull(pairingTimeout) { codes.receive() } ?: return false
                waiting = waiting.copy(failed = null)
                pairing = waiting
                try {
                    pin.finish(code)
                    return true
                } catch (_: AirPlayWrongPin) {
                    // The TV shows a new code for the next try.
                    pin.start()
                    waiting = waiting.copy(failed = true, attempt = (waiting.attempt ?: 1L) + 1)
                    pairing = waiting
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        } finally {
            pairing = null
            pin.close()
        }
    }

    /**
     * Plays [request] on the connected TV, from where it says or else where the profile left off, and follows it
     * there until it ends.
     */
    private suspend fun start(request: PlaybackRequest) {
        val connected = lock.withLock { connection } ?: return
        statusJob?.cancelAndJoinQuietly()
        val begun = runCatching {
            val source = stream(request.videoId)
            val from = request.startPositionSeconds ?: source.resumeSeconds ?: 0.0
            connected.play(source.url, from)
            request.copy(startPositionSeconds = from)
        }.getOrNull() ?: return
        playing = begun
        report(begun.playback(AirPlayStatus(begun.startPositionSeconds ?: 0.0, 0.0, playing = false)))
        statusJob = scope.launch { follow(connected, begun) }
    }

    /**
     * Reports what [connected] plays for [request] until it ends there, or the TV goes, and saves how far it got every
     * so often, on a pause and at the end.
     */
    private suspend fun follow(connected: AirPlayLink, request: PlaybackRequest) {
        var last: AirPlayStatus? = null
        var saved: AirPlayStatus? = null
        var misses = 0
        while (currentCoroutineIsActive()) {
            delay(statusInterval)
            val status = runCatching { connected.status() }.getOrElse {
                // The TV went away (switched off, say): what played there ends.
                null.also { misses = MAX_MISSES }
            }
            if (status == null) {
                // Nothing loaded: not started yet (or again, after a seek), or it ended there.
                if (++misses >= (if (last != null) MAX_MISSES_PLAYED else MAX_MISSES)) break
            } else {
                misses = 0
                report(request.playback(status))
                saved = saveIfDue(request, status, saved)
                last = status
            }
        }
        last?.takeIf { it != saved && it.durationSeconds > 0 }?.let { runCatching { saveProgress(request, it) } }
        if (playing?.videoId == request.videoId) {
            playing = null
            report(null)
        }
    }

    /**
     * Saves how far [status] got when it is due since [saved]: when it first plays, pauses or plays on, and every
     * [SAVE_EVERY_SECONDS]. Returns what is saved now.
     */
    private suspend fun saveIfDue(
        request: PlaybackRequest,
        status: AirPlayStatus,
        saved: AirPlayStatus?,
    ): AirPlayStatus? {
        val due = saved == null || saved.playing != status.playing ||
            status.positionSeconds - saved.positionSeconds !in 0.0..SAVE_EVERY_SECONDS
        if (!due || status.durationSeconds <= 0) return saved
        runCatching { saveProgress(request, status) }
        return status
    }

    /** Sends [action] to the TV after the commands before it, in the order Connect gave them. */
    private fun command(action: suspend (AirPlayLink) -> Unit) {
        commands.trySend(action)
    }

    private fun closeLocked() {
        statusJob?.cancel()
        statusJob = null
        connection?.let { runCatching { it.close() } }
        connection = null
        target = null
        playing = null
    }

    private suspend fun currentCoroutineIsActive(): Boolean = kotlin.coroutines.coroutineContext.isActive

    private companion object {
        val BROWSE_INTERVAL = 15.seconds
        val STATUS_INTERVAL = 1.seconds

        /** How often, in seconds of video, what plays on the TV is saved, as the Mac's own player does. */
        const val SAVE_EVERY_SECONDS = 10.0
        val PAIRING_TIMEOUT = 3.minutes

        /** Codes a TV may ask for in a row before the Mac gives up connecting. */
        const val MAX_PAIRINGS = 3

        /** Status checks without anything loaded before playback counts as over, or never began. */
        const val MAX_MISSES = 15

        /** The same once it played: a TV that seeks by playing again from there is empty for a moment. */
        const val MAX_MISSES_PLAYED = 5

        /** The longest receiver name the server takes. */
        const val MAX_NAME = 80
    }
}

/** A stream the TV can fetch at [url], and where the profile left off in it ([resumeSeconds]), if anywhere. */
internal data class RelayStream(val url: String, val resumeSeconds: Double?)

/** What the TV plays for this request, as Connect reports it. */
internal fun PlaybackRequest.playback(status: AirPlayStatus) = ConnectPlayback(
    durationSeconds = status.durationSeconds.coerceAtLeast(0.0),
    paused = !status.playing,
    positionSeconds = status.positionSeconds.coerceAtLeast(0.0),
    title = title,
    titleId = titleId,
    videoId = videoId,
    episodeId = episodeId,
    subtitle = subtitle,
)

private suspend fun Job.cancelAndJoinQuietly() {
    cancel()
    runCatching { join() }
}

/** An AirPlay connection to one TV, as [AirPlayRelay] uses it. */
internal interface AirPlayLink : Closeable {
    suspend fun play(url: String, startSeconds: Double)

    suspend fun status(): AirPlayStatus?

    suspend fun pause()

    suspend fun resume()

    suspend fun seek(seconds: Double)

    suspend fun stop()
}

/** First-time pairing with the code a TV shows, as [AirPlayRelay] uses it. */
internal interface AirPlayPin : Closeable {
    suspend fun start()

    suspend fun finish(pin: String)
}

/** How [AirPlayRelay] finds TVs and connects to them. */
internal interface AirPlayConnector {
    suspend fun browse(): List<AirPlayReceiver>

    /** Whether [receiver] is this Mac's own AirPlay receiver, which it cannot cast to. */
    fun isThisMac(receiver: AirPlayReceiver): Boolean

    /** Connects; [AirPlayPairingRequired] while the TV wants its code first. */
    suspend fun open(receiver: AirPlayReceiver): AirPlayLink

    fun pin(receiver: AirPlayReceiver): AirPlayPin
}
