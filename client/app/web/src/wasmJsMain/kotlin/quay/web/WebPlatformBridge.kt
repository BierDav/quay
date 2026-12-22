package quay.web

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import quay.api.QuayApiClient
import quay.data.download.DownloadOrder
import quay.data.download.DownloadState
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.tv.TvPlayerDock

/** The browser's side of the shared screens: streaming in the shared player, no offline downloads. */
internal class WebPlatformBridge(private val auth: WebAuth, val profile: String) : QuayPlatformBridge {
    override val downloads: StateFlow<Map<String, DownloadState>> = MutableStateFlow(emptyMap())
    private val pauseOnMeteredState = MutableStateFlow(false)
    override val pauseOnMetered: StateFlow<Boolean> = pauseOnMeteredState.asStateFlow()
    override val supportsDownloads: Boolean get() = false

    override fun setPauseOnMetered(enabled: Boolean) {
        pauseOnMeteredState.value = enabled
    }

    override fun isSeriesTracked(titleId: String): Boolean = false
    override fun setSeriesTracked(titleId: String, tracked: Boolean) = Unit
    override fun downloadedSizeBytes(videoId: String): Long = 0L
    override fun enqueueDownload(videoId: String, label: String, order: DownloadOrder) = Unit
    override fun removeDownload(videoId: String) = Unit

    private val nowPlayingState = MutableStateFlow<PlaybackRequest?>(null)

    /** What the player shows over the app; null while it is closed. */
    val nowPlaying: StateFlow<PlaybackRequest?> = nowPlayingState.asStateFlow()
    val playerDock = TvPlayerDock(onStop = ::closePlayer)

    override fun play(request: PlaybackRequest) {
        nowPlayingState.value = request
        playerDock.show(request.title)
    }

    fun closePlayer() {
        nowPlayingState.value = null
        playerDock.ended()
    }

    override fun openExternalUrl(url: String) = openLink(url)

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T = auth.withSignedInApi(profile, block)
}
