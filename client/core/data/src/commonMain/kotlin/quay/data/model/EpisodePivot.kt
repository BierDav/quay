package quay.data.model

data class EpisodeRef(val episodeId: String, val seasonNumber: Int, val episodeNumber: Int, val videoId: String?)

data class EpisodeProgressRef(
    val episodeId: String,
    val watched: Boolean,
    val positionSeconds: Double,
    val updatedAt: String? = null,
)

data class SmartDownloadPlan(val toDeleteVideoIds: List<String>, val toDownload: List<EpisodeRef>)

/**
 * Resolves the active pivot episode for both "Continue Watching" and "Smart Downloads":
 * - Finds the most recently updated episode with watch progress (tie-broken by latest season/episode).
 * - If that episode is unwatched, returns it (resume).
 * - If that episode is watched, returns the very next episode in (season, episode) order
 *   (regardless of whether that next episode was previously watched), or the last episode if at the finale.
 * - If no progress exists, returns the first episode.
 */
fun resolveNextEpisodePivot(
    episodes: List<EpisodeRef>,
    progressByEpisode: Map<String, EpisodeProgressRef>,
): EpisodeRef? {
    val sorted = episodes.sortedWith(compareBy<EpisodeRef>({ it.seasonNumber }, { it.episodeNumber }))
    if (sorted.isEmpty()) return null

    val latestIndex = sorted.indices
        .filter { progressByEpisode.containsKey(sorted[it].episodeId) }
        .maxWithOrNull(
            compareBy<Int> { progressByEpisode[sorted[it].episodeId]?.updatedAt.orEmpty() }
                .thenBy { it },
        ) ?: return sorted.first()

    val latestProgress = progressByEpisode[sorted[latestIndex].episodeId]
    return if (latestProgress?.watched == true) {
        sorted.getOrNull(latestIndex + 1) ?: sorted[latestIndex]
    } else {
        sorted[latestIndex]
    }
}

/**
 * The episode "Continue watching" and "Watch now" should start: the [resolveNextEpisodePivot] pivot, or, when that
 * episode has no playable video yet, the first later episode that does. Null when nothing from the pivot on is
 * playable (for example, caught up and waiting for the next episode).
 */
fun resolvePlayablePivot(episodes: List<EpisodeRef>, progressByEpisode: Map<String, EpisodeProgressRef>): EpisodeRef? {
    val pivot = resolveNextEpisodePivot(episodes, progressByEpisode) ?: return null
    if (pivot.videoId != null) return pivot
    val sorted = episodes.sortedWith(compareBy<EpisodeRef>({ it.seasonNumber }, { it.episodeNumber }))
    return sorted.drop(sorted.indexOf(pivot)).firstOrNull { it.videoId != null }
}

/**
 * Computes which older downloaded episodes to delete and which upcoming episodes to download
 * when the user starts watching [activeEpisodeId].
 */
fun smartDownloadPlan(
    episodes: List<EpisodeRef>,
    activeEpisodeId: String,
    downloadedVideoIds: Set<String>,
    windowSize: Int = 5,
): SmartDownloadPlan {
    val sorted = episodes.sortedWith(compareBy<EpisodeRef>({ it.seasonNumber }, { it.episodeNumber }))
    val activeIdx = sorted.indexOfFirst { it.episodeId == activeEpisodeId }
    if (activeIdx < 0) return SmartDownloadPlan(emptyList(), emptyList())

    val toDelete = sorted.subList(0, activeIdx)
        .mapNotNull { it.videoId }
        .filter { it in downloadedVideoIds }

    val hasAnyShowDownload = sorted.any { it.videoId != null && it.videoId in downloadedVideoIds }
    val toDownload = if (hasAnyShowDownload) {
        sorted.drop(activeIdx)
            .filter { it.videoId != null }
            .take(windowSize)
            .filter { it.videoId !in downloadedVideoIds }
    } else {
        emptyList()
    }
    return SmartDownloadPlan(toDeleteVideoIds = toDelete, toDownload = toDownload)
}

fun formatDownloadSpeed(bytesPerSecond: Long): String {
    if (bytesPerSecond <= 0L) return ""
    return when {
        bytesPerSecond >= 1_048_576L -> {
            val mb = (bytesPerSecond * 10L) / 1_048_576L
            "${mb / 10}.${mb % 10} MB/s"
        }

        bytesPerSecond >= 1_024L -> "${bytesPerSecond / 1_024L} KB/s"

        else -> "$bytesPerSecond B/s"
    }
}
