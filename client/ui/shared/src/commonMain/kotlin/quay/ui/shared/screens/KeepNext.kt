package quay.ui.shared.screens

import app.cash.sqldelight.async.coroutines.awaitAsList
import kotlinx.coroutines.withContext
import quay.data.db.SelectShowEpisodes
import quay.data.download.DownloadOrder
import quay.data.model.EpisodeRef
import quay.data.model.smartDownloadPlan
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.IoDispatcher
import quay.ui.shared.QuayPlatformBridge

internal fun SelectShowEpisodes.ref() = EpisodeRef(id, season_number.toInt(), episode_number.toInt(), video_id)

/**
 * [ref] for downloads: an episode whose package is still being made ([SelectShowEpisodes.live]) plays, but has
 * nothing to download until it is ready.
 */
internal fun SelectShowEpisodes.downloadRef() =
    EpisodeRef(id, season_number.toInt(), episode_number.toInt(), video_id.takeUnless { live })

/** How notifications name an episode's download. */
internal fun episodeDownloadLabel(showName: String, episode: EpisodeRef) =
    "$showName S${episode.seasonNumber}E${episode.episodeNumber}"

/** Where an episode of the show [titleId] waits in the download queue: after the show's earlier episodes. */
internal fun episodeDownloadOrder(titleId: String, episode: EpisodeRef) =
    DownloadOrder(titleId, episode.seasonNumber, episode.episodeNumber)

/**
 * Keep next, run whenever an episode starts playing, from the title page or the Downloads page: for a show with keep
 * next on, the downloads of episodes before [episodeId] go and the next [SMART_DOWNLOAD_WINDOW] download.
 */
internal suspend fun keepNextFrom(
    platform: QuayPlatformBridge,
    store: ProfileSyncStore,
    titleId: String,
    episodeId: String,
    showName: String,
) {
    if (!platform.supportsDownloads || !platform.isSeriesTracked(titleId)) return
    val episodes = withContext(IoDispatcher) {
        store.session.database.titlesQueries.selectShowEpisodes(titleId).awaitAsList()
    }.map { it.downloadRef() }
    // Keep next may have been turned off while the episodes loaded.
    if (!platform.isSeriesTracked(titleId)) return
    val plan = smartDownloadPlan(episodes, episodeId, platform.downloads.value.keys, SMART_DOWNLOAD_WINDOW)
    plan.toDeleteVideoIds.forEach(platform::removeDownload)
    plan.toDownload.forEach { episode ->
        episode.videoId?.let {
            platform.enqueueDownload(
                it,
                episodeDownloadLabel(showName, episode),
                episodeDownloadOrder(titleId, episode),
            )
        }
    }
}
