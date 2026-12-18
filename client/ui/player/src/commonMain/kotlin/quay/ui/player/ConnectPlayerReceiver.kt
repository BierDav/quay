package quay.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.connect.ConnectCastTargets
import quay.ui.shared.connect.ConnectPlayerList
import quay.ui.shared.connect.ConnectReceiver
import quay.ui.shared.connect.QuayConnect
import quay.ui.shared.connect.toConnectPlayback

/**
 * Carries out Connect's commands in the shared player (macOS and the browser): [play] opens the player through
 * the app, the rest act on the session that is open ([bind]) and do nothing while none is.
 */
class ConnectPlayerReceiver(private val open: (PlaybackRequest) -> Unit) : ConnectReceiver {
    private var session: PlayerSession? = null
    private var request: PlaybackRequest? = null
    private var close: () -> Unit = {}
    private var away: () -> Boolean = { false }

    /**
     * Makes [session], which plays [request], the one commands act on until [unbind]; [close] closes its player. While
     * [away] is true the session plays somewhere Connect cannot follow (e.g. Google Cast), and commands leave it alone.
     */
    fun bind(
        session: PlayerSession,
        close: () -> Unit,
        away: () -> Boolean = { false },
        request: PlaybackRequest? = null,
    ) {
        this.session = session
        this.request = request
        this.close = close
        this.away = away
    }

    fun unbind(session: PlayerSession) {
        if (this.session === session) {
            this.session = null
            request = null
            close = {}
            away = { false }
        }
    }

    /**
     * What the player plays, from where it stands, for a receiver to go on with; it closes the player. Null while
     * none plays here, and for a YouTube trailer, which plays on here: no receiver can fetch it.
     */
    fun takeOver(): PlaybackRequest? {
        val current = here ?: return null
        val playing = request?.takeUnless { it.trailer } ?: return null
        val position = current.positionMs / MILLIS_PER_SECOND
        close()
        return playing.copy(startPositionSeconds = position)
    }

    /** The session commands act on, unless it plays elsewhere. */
    private val here: PlayerSession? get() = session?.takeUnless { away() }

    override fun play(request: PlaybackRequest) = open(request)

    override fun pause() {
        here?.pause()
    }

    override fun resume() {
        here?.play()
    }

    override fun seek(positionSeconds: Double) {
        here?.seekTo((positionSeconds * MILLIS_PER_SECOND).toLong())
    }

    override fun stop() {
        if (here != null) close()
    }

    override fun volume(level: Double) {
        here?.player?.volume = level.toFloat()
    }
}

/**
 * Connects the open player to Quay Connect: commands for this device act on [session], and what it plays is
 * reported as it changes; closing the player reports that nothing plays here any more. While [away] is true
 * (e.g. Google Cast plays it while the page's player waits paused), Connect sees nothing playing here and
 * commands leave the player alone.
 */
@Composable
fun ConnectPlayerEffect(
    connect: QuayConnect,
    receiver: ConnectPlayerReceiver,
    request: PlaybackRequest,
    session: PlayerSession,
    close: () -> Unit,
    away: () -> Boolean = { false },
) {
    val currentAway by rememberUpdatedState(away)
    DisposableEffect(receiver, session) {
        receiver.bind(session, close, away = { currentAway() }, request = request)
        onDispose {
            receiver.unbind(session)
            connect.report(null)
        }
    }
    LaunchedEffect(connect, session) {
        snapshotFlow {
            if (currentAway()) return@snapshotFlow null
            request.toConnectPlayback(session.status, session.player.volume.toDouble())
        }.collect(connect::report)
    }
}

/**
 * The player's Connect side card: exactly the Connect bar's list ([ConnectPlayerList]), the profile's devices with
 * the selected one marked and what this device can cast to ([cast]), itself or through another device, in the
 * player's ink. Any pick closes the card ([close]).
 */
@Composable
fun ConnectPlayerPanel(connect: QuayConnect, cast: ConnectCastTargets?, close: () -> Unit) {
    ConnectPlayerList(connect, cast, close, PlayerIconInk)
}

private const val MILLIS_PER_SECOND = 1_000.0
