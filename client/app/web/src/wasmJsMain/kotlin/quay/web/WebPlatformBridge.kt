package quay.web

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import quay.api.QuayApiClient
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge

/** The browser's side of the shared screens: streaming in the shared player, no offline downloads. */
internal class WebPlatformBridge(private val auth: WebAuth) : QuayPlatformBridge {
    override val downloadProgress: StateFlow<Map<String, Float>> = MutableStateFlow(emptyMap())
    override val downloadSpeedBytesPerSec: StateFlow<Map<String, Long>> = MutableStateFlow(emptyMap())
    private val pauseOnMeteredState = MutableStateFlow(false)
    override val pauseOnMetered: StateFlow<Boolean> = pauseOnMeteredState.asStateFlow()
    override val supportsDownloads: Boolean get() = false

    override fun setPauseOnMetered(enabled: Boolean) {
        pauseOnMeteredState.value = enabled
    }

    override fun isSeriesTracked(titleId: String): Boolean = false
    override fun setSeriesTracked(titleId: String, tracked: Boolean) = Unit
    override fun listDownloadedVideoIds(): List<String> = emptyList()
    override fun downloadedSizeBytes(videoId: String): Long = 0L
    override fun refreshCompletedDownloads(videoIds: List<String>) = Unit
    override fun enqueueDownload(videoId: String, label: String) = Unit
    override fun removeDownload(videoId: String) = Unit

    private val nowPlayingState = MutableStateFlow<PlaybackRequest?>(null)

    /** What the player shows over the app; null while it is closed. */
    val nowPlaying: StateFlow<PlaybackRequest?> = nowPlayingState.asStateFlow()

    override fun play(request: PlaybackRequest) {
        nowPlayingState.value = request
    }

    fun closePlayer() {
        nowPlayingState.value = null
    }

    override fun openExternalUrl(url: String) = openInNewTab(url)

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T = auth.withSignedInApi(block)
}
