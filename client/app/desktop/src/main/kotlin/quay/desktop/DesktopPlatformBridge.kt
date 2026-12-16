package quay.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import quay.api.QuayApiClient
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import java.awt.Desktop
import java.net.URI

/** macOS implementation of the shared screens' platform contract: in-app playback, Application Support storage. */
internal class DesktopPlatformBridge(private val auth: DesktopAuth, private val hostScope: CoroutineScope) :
    QuayPlatformBridge {
    override val downloadProgress = DesktopDownloads.progress
    override val downloadSpeedBytesPerSec = DesktopDownloads.speedBytesPerSec
    override val downloadErrors = DesktopDownloads.errors
    override val pauseOnMetered = DesktopDownloads.pauseOnMetered
    override val playsTrailers = true

    private val _nowPlaying = MutableStateFlow<PlaybackRequest?>(null)

    /** The episode the full-window player shows, or null while browsing. */
    val nowPlaying: StateFlow<PlaybackRequest?> = _nowPlaying.asStateFlow()

    override fun setPauseOnMetered(enabled: Boolean) = DesktopDownloads.setPauseOnMetered(enabled)
    override fun isSeriesTracked(titleId: String) = DesktopDownloads.isSeriesTracked(titleId)
    override fun setSeriesTracked(titleId: String, tracked: Boolean) =
        DesktopDownloads.setSeriesTracked(titleId, tracked)
    override fun listDownloadedVideoIds() = DesktopDownloads.listDownloadedVideoIds()
    override fun downloadedSizeBytes(videoId: String) = DesktopDownloads.downloadedSizeBytes(videoId)
    override fun refreshCompletedDownloads(videoIds: List<String>) {
        DesktopDownloads.refreshCompleted(videoIds)
        DesktopDownloads.refreshInterrupted()
    }

    override fun enqueueDownload(videoId: String, label: String) = DesktopDownloads.enqueue(auth, hostScope, videoId)
    override fun removeDownload(videoId: String) = DesktopDownloads.remove(videoId)
    override fun retryDownload(videoId: String) = DesktopDownloads.enqueue(auth, hostScope, videoId)

    override fun play(request: PlaybackRequest) {
        _nowPlaying.value = request
    }

    fun closePlayer() {
        _nowPlaying.value = null
    }

    override fun openExternalUrl(url: String) {
        runCatching { if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI(url)) }
    }

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T = auth.withSignedInApi(block)
}
