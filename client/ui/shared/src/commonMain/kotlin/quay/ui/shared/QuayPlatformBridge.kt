package quay.ui.shared

import kotlinx.coroutines.flow.StateFlow
import quay.api.QuayApiClient

data class PlaybackRequest(
    val titleId: String,
    val episodeId: String?,
    val videoId: String,
    val title: String,
    val subtitle: String?,
)

interface QuayPlatformBridge {
    val downloadProgress: StateFlow<Map<String, Float>>
    val downloadSpeedBytesPerSec: StateFlow<Map<String, Long>>
    val pauseOnMetered: StateFlow<Boolean>

    fun setPauseOnMetered(enabled: Boolean)
    fun isSeriesTracked(titleId: String): Boolean
    fun setSeriesTracked(titleId: String, tracked: Boolean)
    fun listDownloadedVideoIds(): List<String>
    fun downloadedSizeBytes(videoId: String): Long
    fun refreshCompletedDownloads(videoIds: List<String>)
    fun enqueueDownload(videoId: String, label: String)
    fun removeDownload(videoId: String)
    fun play(request: PlaybackRequest)
    fun openExternalUrl(url: String)
    suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T
}
