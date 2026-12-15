package quay.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.connect.ConnectDeviceList
import quay.ui.shared.connect.ConnectReceiver
import quay.ui.shared.connect.QuayConnect
import quay.ui.shared.connect.toConnectPlayback

/**
 * Carries out Connect's commands in the shared player (macOS and the browser): [play] opens the player through
 * the app, the rest act on the session that is open ([bind]) and do nothing while none is.
 */
class ConnectPlayerReceiver(private val open: (PlaybackRequest) -> Unit) : ConnectReceiver {
    private var session: PlayerSession? = null
    private var close: () -> Unit = {}
    private var away: () -> Boolean = { false }

    /**
     * Makes [session] the one commands act on until [unbind]; [close] closes its player. While [away] is true the
     * session plays somewhere Connect cannot follow (e.g. Google Cast), and commands leave it alone.
     */
    fun bind(session: PlayerSession, close: () -> Unit, away: () -> Boolean = { false }) {
        this.session = session
        this.close = close
        this.away = away
    }

    fun unbind(session: PlayerSession) {
        if (this.session === session) {
            this.session = null
            close = {}
            away = { false }
        }
    }

    /** The session commands act on, unless it plays elsewhere. */
    private val here: PlayerSession? get() = session?.takeUnless { away() }

    override fun play(request: PlaybackRequest) = open(request)

    override fun pause() {
        here?.player?.takeIf { it.isPlaying }?.pause()
    }

    override fun resume() {
        here?.let { if (!it.player.isPlaying) it.togglePlay() }
    }

    override fun seek(positionSeconds: Double) {
        here?.seekTo((positionSeconds * MILLIS_PER_SECOND).toLong())
    }

    override fun stop() {
        if (here != null) close()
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
        receiver.bind(session, close) { currentAway() }
        onDispose {
            receiver.unbind(session)
            connect.report(null)
        }
    }
    LaunchedEffect(connect, session) {
        snapshotFlow {
            val player = session.player
            if (currentAway()) return@snapshotFlow null
            request.toConnectPlayback(
                positionSeconds = session.positionMs / MILLIS_PER_SECOND,
                durationSeconds = session.durationMs / MILLIS_PER_SECOND,
                // Loading counts as paused, so other devices don't run the clock ahead of a stalled start.
                paused = !player.isPlaying || session.loading,
            )
        }.collect(connect::report)
    }
}

/**
 * The player's Connect side card: the profile's devices (picking another moves playback there at the same
 * position), then the platform's own [receivers] (AirPlay, Cast) as [PlayerReceiverRow]s.
 */
@Composable
fun ColumnScope.ConnectPlayerPanel(
    connect: QuayConnect,
    close: () -> Unit,
    receivers: @Composable ColumnScope.() -> Unit = {},
) {
    val devices by connect.devices.collectAsStateWithLifecycle()
    val online by connect.online.collectAsStateWithLifecycle()
    ConnectDeviceList(
        connect = connect,
        devices = devices,
        online = online,
        contentColor = PlayerIconInk,
        onPick = { device -> if (device.id != connect.identity.id) close() },
    )
    receivers()
}

/** One of the platform's own receivers in the Connect card, e.g. AirPlay or Google Cast. */
@Composable
fun PlayerReceiverRow(
    icon: ImageVector,
    label: String,
    detail: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    val tint = if (active) MaterialTheme.colorScheme.primary else PlayerIconInk
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier.size(40.dp).clip(CircleShape).background(tint.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = tint)
        }
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleSmall, color = tint)
            detail?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = PlayerIconInk.copy(alpha = 0.85f))
            }
        }
    }
}

private const val MILLIS_PER_SECOND = 1_000.0
