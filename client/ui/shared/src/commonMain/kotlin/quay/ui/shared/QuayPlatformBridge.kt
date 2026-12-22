package quay.ui.shared

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import quay.api.QuayApiClient
import quay.data.download.DownloadOrder
import quay.data.download.DownloadState
import quay.data.repository.LibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileActions
import quay.ui.shared.screens.ProfileChoice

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
    /** Opens paused instead of playing at once: set when the app reopens a player that was paused or quit long ago. */
    val startPaused: Boolean = false,
)

private val NO_BYTES: StateFlow<Long> = MutableStateFlow(0L)

/**
 * The signed-in profile that every shared screen reads from. [profiles] are all those signed in on this device,
 * this one among them, to pick from and manage.
 */
data class QuaySession(
    val name: String,
    val server: String,
    val store: ProfileSyncStore,
    val library: LibraryRepository,
    val error: String? = null,
    val profiles: DeviceProfiles = DeviceProfiles(emptyList(), NoProfileActions),
) {
    /** This profile among [profiles]. */
    val open: ProfileChoice?
        get() = profiles.choices.firstOrNull { it.server == server && it.id == store.profileId.value }
}

private object NoProfileActions : ProfileActions {
    override fun pick(profile: ProfileChoice) = Unit

    override fun add() = Unit

    override fun setDefault(profile: ProfileChoice?) = Unit

    override fun signOut(profile: ProfileChoice) = Unit
}

/**
 * Everything the shared screens need from the host platform. Phone and macOS implement the same
 * contract, so every screen offers the same features on both; only the mechanics differ (ExoPlayer on
 * Android, AVFoundation on macOS, notifications vs. none, and so on).
 */
interface QuayPlatformBridge {
    /**
     * Every download by video ID: running, paused, failed or done. A failed download stays listed, with why it
     * stopped, until it is retried or removed.
     */
    val downloads: StateFlow<Map<String, DownloadState>>
    val pauseOnMetered: StateFlow<Boolean>

    /** How much the stream cache may keep on disk, or null where streams are not cached (the browser). */
    val streamCacheBytes: StateFlow<Long>? get() = null

    /** How much the stream cache keeps on disk now. */
    val streamCacheUsedBytes: StateFlow<Long> get() = NO_BYTES

    /** Whether this platform keeps offline copies; the browser streams only, so it hides every download control. */
    val supportsDownloads: Boolean get() = true

    /**
     * Whether [play] streams YouTube trailers ([PlaybackRequest.trailer]) in Quay's own player. The browser
     * cannot reach YouTube's streams, so it opens trailers on YouTube instead.
     */
    val playsTrailers: Boolean get() = false

    fun setPauseOnMetered(enabled: Boolean)
    fun setStreamCacheBytes(bytes: Long) = Unit
    fun isSeriesTracked(titleId: String): Boolean
    fun setSeriesTracked(titleId: String, tracked: Boolean)
    fun downloadedSizeBytes(videoId: String): Long

    /** Reads the downloads on disk, such as finished ones, or ones that stopped when the app quit. */
    suspend fun refreshDownloads() = Unit

    /** Queues [videoId]; [order] says where in the queue, see [DownloadOrder]. */
    fun enqueueDownload(videoId: String, label: String, order: DownloadOrder)
    fun removeDownload(videoId: String)

    /** Starts a failed download again where it stopped; [order] places it if it kept no order of its own. */
    fun retryDownload(videoId: String, order: DownloadOrder) = Unit
    fun play(request: PlaybackRequest)
    fun openExternalUrl(url: String)
    suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T
}
