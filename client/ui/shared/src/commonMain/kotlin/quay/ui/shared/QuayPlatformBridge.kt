package quay.ui.shared

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import quay.api.QuayApiClient
import quay.data.repository.LibraryRepository
import quay.data.sync.ProfileSyncStore

data class PlaybackRequest(
    val titleId: String,
    val episodeId: String?,
    val videoId: String,
    val title: String,
    val subtitle: String?,
    /**
     * A trailer the device streams straight from YouTube: [videoId] is the YouTube video ID, and playing it
     * saves no progress and offers no intro markers for the title.
     */
    val trailer: Boolean = false,
    /** Where to start instead of the saved position: set when playback moves here from another device. */
    val startPositionSeconds: Double? = null,
)

private val NO_DOWNLOAD_ERRORS: StateFlow<Map<String, String>> = MutableStateFlow(emptyMap())

/** The signed-in profile that every shared screen reads from. */
data class QuaySession(
    val name: String,
    val server: String,
    val store: ProfileSyncStore,
    val library: LibraryRepository,
    val error: String? = null,
)

/**
 * Everything the shared screens need from the host platform. Phone and macOS implement the same
 * contract, so every screen offers the same features on both; only the mechanics differ (ExoPlayer on
 * Android, AVFoundation on macOS, notifications vs. none, and so on).
 */
interface QuayPlatformBridge {
    val downloadProgress: StateFlow<Map<String, Float>>
    val downloadSpeedBytesPerSec: StateFlow<Map<String, Long>>

    /** Why each failed download stopped, by video ID; a failed download stays listed until retried or removed. */
    val downloadErrors: StateFlow<Map<String, String>> get() = NO_DOWNLOAD_ERRORS
    val pauseOnMetered: StateFlow<Boolean>

    /** Whether this platform keeps offline copies; the browser streams only, so it hides every download control. */
    val supportsDownloads: Boolean get() = true

    /**
     * Whether [play] streams YouTube trailers ([PlaybackRequest.trailer]) in Quay's own player. The browser
     * cannot reach YouTube's streams, so it opens trailers on YouTube instead.
     */
    val playsTrailers: Boolean get() = false

    fun setPauseOnMetered(enabled: Boolean)
    fun isSeriesTracked(titleId: String): Boolean
    fun setSeriesTracked(titleId: String, tracked: Boolean)
    fun listDownloadedVideoIds(): List<String>
    fun downloadedSizeBytes(videoId: String): Long
    fun refreshCompletedDownloads(videoIds: List<String>)
    fun enqueueDownload(videoId: String, label: String)
    fun removeDownload(videoId: String)

    /** Starts a failed download again where it stopped. */
    fun retryDownload(videoId: String) = Unit
    fun play(request: PlaybackRequest)
    fun openExternalUrl(url: String)
    suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T
}
