package quay.desktop.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import quay.data.download.StreamUrl
import quay.data.download.masterAddress
import quay.data.sync.ProfileSyncStore
import quay.desktop.DesktopAuth
import quay.desktop.DesktopConnect
import quay.desktop.DesktopDownloads
import quay.desktop.DesktopPlatformBridge
import quay.desktop.MacNative
import quay.desktop.pip.MacPip
import quay.desktop.pip.nativeSessionId
import quay.ui.player.ConnectPlayerEffect
import quay.ui.player.KeepPlayerState
import quay.ui.player.PlayerBackend
import quay.ui.player.PlayerScreen
import quay.ui.player.PlayerStream
import quay.ui.shared.restore.UiStateKeeper
import quay.youtube.YouTubeStreamResolver

/**
 * Streams for the macOS player. Finished downloads and single-variant streams use the local HLS server.
 * Adaptive streams go directly to AVPlayer so it can observe network throughput. Downloads pause while streaming.
 * Trailers stream straight from YouTube.
 */
internal class DesktopPlayerBackend(
    private val auth: DesktopAuth,
    /** The profile that plays: the player streams as it, and only while it is open. */
    private val profile: String,
    private val youtube: YouTubeStreamResolver = YouTubeStreamResolver(),
) : PlayerBackend {
    override suspend fun open(videoId: String): PlayerStream {
        val local = withContext(Dispatchers.IO) { LocalHlsServer.playlistUrl(videoId) }
        if (local != null) return PlayerStream(local, downloaded = true)
        val hold = DesktopDownloads.gate.holdForStream()
        val remote = runCatching { auth.startPlayback(videoId, profile) }.onFailure { hold.release() }.getOrThrow()
        val session = DesktopDownloads.streamCache.open(
            videoId,
            remote.streamUrl,
            remote.packageId,
            cacheAdaptiveStreams = false,
            surround = StreamBandwidth.allowsSurround(),
        ) {
            auth.startPlayback(videoId, profile).let { StreamUrl(it.streamUrl, it.packageId) }
        }
        // Cancelled, or offline while reading the package: the player tries again with a new session.
        val directUrl = runCatching { session.directUrl() }.onFailure {
            session.close()
            hold.release()
        }.getOrThrow()
        // A package the server still makes grows until it ends; the player shows the whole video's duration.
        val live = if (remote.live == true) remote.durationSeconds ?: 0.0 else null
        if (directUrl != null) {
            val bandwidth = session.directFallbackBandwidth
            session.close()
            // With somewhere to go but the larger rendition when a request times out (StreamBandwidth.m).
            val url = masterAddress(directUrl, session.directSurround, failover = bandwidth != null)
            return PlayerStream(
                url = url,
                positionSeconds = remote.positionSeconds,
                release = {
                    LocalHlsServer.releaseAlone(videoId, url)
                    hold.release()
                },
                shareUrl = directUrl,
                liveDurationSeconds = live,
                beforeSeek = { player, target ->
                    if (bandwidth != null && MacNative.loaded) {
                        player.nativeSessionId()?.let { MacPip.prepareSeek(it, bandwidth.toDouble(), target) }
                    }
                },
                // AVPlayer only takes a limit: it plays less than that as it sees fit, and what it has loaded first.
                resolutions = session.directResolutions.associateWith { resolution ->
                    { startMs -> LocalHlsServer.aloneUrl(videoId, url, resolution, startMs) }
                },
            )
        }
        return PlayerStream(
            url = LocalHlsServer.streamUrl(session),
            positionSeconds = remote.positionSeconds,
            release = {
                LocalHlsServer.release(session)
                session.close()
                hold.release()
            },
            shareUrl = remote.streamUrl,
            onPosition = session::position,
            liveDurationSeconds = live,
        )
    }

    override suspend fun openTrailer(youtubeId: String): PlayerStream {
        val hold = DesktopDownloads.gate.holdForStream()
        val stream = runCatching { youtube.resolve(youtubeId) }.onFailure { hold.release() }.getOrThrow()
        return PlayerStream(stream.url, release = hold::release)
    }
}

/**
 * Shows the full-window player over the app while the bridge has something to play, and keeps what it plays in
 * [uiState] so a restart reopens it.
 */
@Composable
internal fun NowPlaying(
    platform: DesktopPlatformBridge,
    store: ProfileSyncStore,
    auth: DesktopAuth,
    hostScope: CoroutineScope,
    window: TaoPlayerWindow,
    connect: DesktopConnect,
    uiState: UiStateKeeper? = null,
) {
    val request by platform.nowPlaying.collectAsStateWithLifecycle()
    val backend = remember(auth, platform.profile) { DesktopPlayerBackend(auth, platform.profile) }
    request?.let { current ->
        // One player per show: the next episode takes over the window as it stands (full screen, say), while
        // the player itself starts a new session for it.
        key(current.titleId, current.trailer) {
            PlayerScreen(
                request = current,
                processing = connect.connect.processing,
                store = store,
                backend = backend,
                hostScope = hostScope,
                window = window,
                close = platform::closePlayer,
                playNext = platform::play,
                extras = { session ->
                    KeepPlayerState(uiState, current, session)
                    ConnectPlayerEffect(connect.connect, connect.receiver, current, session, platform::closePlayer)
                    rememberDesktopPlayerExtras(session, window, connect, platform::closePlayer)
                },
            )
        }
    }
}
