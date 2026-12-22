package quay.desktop

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import quay.api.QuayApiClient
import quay.data.download.DownloadOrder
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import java.awt.Desktop
import java.net.URI

/**
 * macOS implementation of the shared screens' platform contract: in-app playback, Application Support storage. It
 * belongs to the open [profile]: its server calls go out as that profile only.
 */
internal class DesktopPlatformBridge(private val auth: DesktopAuth, val profile: String) : QuayPlatformBridge {
    init {
        DesktopDownloads.attach(auth)
    }

    override val downloads = DesktopDownloads.engine.downloads
    override val pauseOnMetered = DesktopDownloads.pauseOnMetered
    override val streamCacheBytes = DesktopDownloads.streamCacheBytes
    override val streamCacheUsedBytes = DesktopDownloads.streamCache.usedBytes
    override val playsTrailers = true

    private val _nowPlaying = MutableStateFlow<PlaybackRequest?>(null)

    /** The episode the full-window player shows, or null while browsing. */
    val nowPlaying: StateFlow<PlaybackRequest?> = _nowPlaying.asStateFlow()

    override fun setPauseOnMetered(enabled: Boolean) = DesktopDownloads.setPauseOnMetered(enabled)
    override fun setStreamCacheBytes(bytes: Long) = DesktopDownloads.setStreamCacheBytes(bytes)
    override fun isSeriesTracked(titleId: String) = DesktopDownloads.isSeriesTracked(titleId)
    override fun setSeriesTracked(titleId: String, tracked: Boolean) =
        DesktopDownloads.setSeriesTracked(titleId, tracked)
    override fun downloadedSizeBytes(videoId: String) = DesktopDownloads.engine.sizeBytes(videoId)
    override suspend fun refreshDownloads() = DesktopDownloads.engine.refresh()
    override fun enqueueDownload(videoId: String, label: String, order: DownloadOrder) =
        DesktopDownloads.engine.enqueue(videoId, label, order)
    override fun removeDownload(videoId: String) = DesktopDownloads.engine.remove(videoId)
    override fun retryDownload(videoId: String, order: DownloadOrder) = DesktopDownloads.engine.retry(videoId, order)

    /** Takes a video this Mac would open itself while it casts to a TV instead; true when it did. */
    var castsInstead: (PlaybackRequest) -> Boolean = { false }

    override fun play(request: PlaybackRequest) {
        if (castsInstead(request)) return
        _nowPlaying.value = request
    }

    fun closePlayer() {
        _nowPlaying.value = null
    }

    override fun openExternalUrl(url: String) {
        runCatching { if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI(url)) }
    }

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T = auth.withSignedInApi(profile, block)
}
