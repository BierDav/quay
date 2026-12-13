package quay.data.model

import kotlin.test.Test
import kotlin.test.assertEquals

class EpisodePivotTest {
    private val episodes = listOf(
        EpisodeRef("e1", 1, 1, "v1"),
        EpisodeRef("e2", 1, 2, "v2"),
        EpisodeRef("e3", 1, 3, "v3"),
        EpisodeRef("e4", 1, 4, "v4"),
        EpisodeRef("e5", 1, 5, "v5"),
        EpisodeRef("e6", 1, 6, "v6"),
    )

    @Test
    fun pivotReturnsInProgressEpisodeWhenUnwatched() {
        val progress = mapOf(
            "e1" to
                EpisodeProgressRef("e1", watched = true, positionSeconds = 2400.0, updatedAt = "2026-01-01T10:00:00Z"),
            "e2" to
                EpisodeProgressRef("e2", watched = false, positionSeconds = 600.0, updatedAt = "2026-01-02T10:00:00Z"),
        )
        assertEquals("e2", resolveNextEpisodePivot(episodes, progress)?.episodeId)
    }

    @Test
    fun pivotReturnsNextEpisodeEvenIfNextWasPreviouslyWatched() {
        val progress = mapOf(
            "e2" to
                EpisodeProgressRef("e2", watched = true, positionSeconds = 2400.0, updatedAt = "2026-01-05T10:00:00Z"),
            "e3" to
                EpisodeProgressRef("e3", watched = true, positionSeconds = 2400.0, updatedAt = "2026-01-01T10:00:00Z"),
        )
        assertEquals("e3", resolveNextEpisodePivot(episodes, progress)?.episodeId)
    }

    @Test
    fun playablePivotSkipsAheadToTheNextEpisodeWithAVideo() {
        val withGap = episodes.map { if (it.episodeId == "e2") it.copy(videoId = null) else it }
        val progress = mapOf(
            "e1" to
                EpisodeProgressRef("e1", watched = true, positionSeconds = 2400.0, updatedAt = "2026-01-01T10:00:00Z"),
        )
        assertEquals("e2", resolveNextEpisodePivot(withGap, progress)?.episodeId)
        assertEquals("e3", resolvePlayablePivot(withGap, progress)?.episodeId)
    }

    @Test
    fun playablePivotIsNullWhenCaughtUpWithNothingNewToPlay() {
        val upToE4 = episodes.map { if (it.episodeNumber > 4) it.copy(videoId = null) else it }
        val progress = mapOf(
            "e4" to
                EpisodeProgressRef("e4", watched = true, positionSeconds = 2400.0, updatedAt = "2026-01-04T10:00:00Z"),
        )
        assertEquals("e5", resolveNextEpisodePivot(upToE4, progress)?.episodeId)
        assertEquals(null, resolvePlayablePivot(upToE4, progress))
    }

    @Test
    fun smartDownloadPlanDeletesOlderAndEnqueuesNextWindow() {
        val plan = smartDownloadPlan(
            episodes = episodes,
            activeEpisodeId = "e3",
            downloadedVideoIds = setOf("v1", "v2", "v3", "v4"),
            windowSize = 3,
        )
        assertEquals(listOf("v1", "v2"), plan.toDeleteVideoIds)
        assertEquals(listOf("v5"), plan.toDownload.map { it.videoId })
    }

    @Test
    fun formatDownloadSpeedFormatsUnits() {
        assertEquals("", formatDownloadSpeed(0))
        assertEquals("512 B/s", formatDownloadSpeed(512))
        assertEquals("500 KB/s", formatDownloadSpeed(500 * 1024))
        assertEquals("12.5 MB/s", formatDownloadSpeed((12.5 * 1024 * 1024).toLong()))
    }
}
