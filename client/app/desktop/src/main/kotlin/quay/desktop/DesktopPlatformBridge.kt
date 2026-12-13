package quay.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import quay.api.QuayApiClient
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import java.awt.Desktop
import java.net.URI

/** macOS implementation of the shared screens' platform contract: IINA playback, Application Support storage. */
internal class DesktopPlatformBridge(
    private val auth: DesktopAuth,
    private val store: ProfileSyncStore,
    private val hostScope: CoroutineScope,
    private val uiScope: CoroutineScope,
    private val onError: suspend (String) -> Unit,
) : QuayPlatformBridge {
    override val downloadProgress = DesktopDownloads.progress
    override val downloadSpeedBytesPerSec = DesktopDownloads.speedBytesPerSec
    override val pauseOnMetered = DesktopDownloads.pauseOnMetered

    override fun setPauseOnMetered(enabled: Boolean) = DesktopDownloads.setPauseOnMetered(enabled)
    override fun isSeriesTracked(titleId: String) = DesktopDownloads.isSeriesTracked(titleId)
    override fun setSeriesTracked(titleId: String, tracked: Boolean) =
        DesktopDownloads.setSeriesTracked(titleId, tracked)
    override fun listDownloadedVideoIds() = DesktopDownloads.listDownloadedVideoIds()
    override fun downloadedSizeBytes(videoId: String) = DesktopDownloads.downloadedSizeBytes(videoId)
    override fun refreshCompletedDownloads(videoIds: List<String>) = DesktopDownloads.refreshCompleted(videoIds)
    override fun enqueueDownload(videoId: String, label: String) = DesktopDownloads.enqueue(auth, hostScope, videoId)
    override fun removeDownload(videoId: String) = DesktopDownloads.remove(videoId)

    override fun play(request: PlaybackRequest) {
        uiScope.launch {
            DesktopIinaLauncher.launch(
                DesktopPlaybackRequest(
                    titleId = request.titleId,
                    episodeId = request.episodeId,
                    videoId = request.videoId,
                    title = request.title,
                    subtitle = request.subtitle,
                ),
                store,
                auth,
                hostScope,
            ).onFailure { err -> onError(err.message ?: "Could not open IINA.") }
        }
    }

    override fun openExternalUrl(url: String) {
        runCatching { if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI(url)) }
    }

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T = auth.withSignedInApi(block)
}
