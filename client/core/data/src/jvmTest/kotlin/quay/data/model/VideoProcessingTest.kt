package quay.data.model

import quay.api.connect.ConnectVideoProcessing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class VideoProcessingTest {
    private fun row(
        id: String,
        episodeId: String?,
        state: VideoState,
        stage: String?,
        progress: Double?,
        at: String,
        playable: Double? = null,
    ) = ConnectVideoProcessing(
        id = id,
        titleId = "title",
        episodeId = episodeId,
        state = state.wireValue,
        stage = stage,
        progress = progress,
        durationSeconds = playable?.let { 2_640.0 },
        playableSeconds = playable,
        createdAt = Instant.parse(at),
    )

    @Test
    fun keepsTheNewestVideoOfEachSlot() {
        val rows = listOf(
            row("a", "e1", VideoState.FAILED, null, null, "2026-12-13T04:00:00Z"),
            row("b", "e1", VideoState.PACKAGING, "encoding", 0.61, "2026-12-14T04:00:00Z"),
            row("c", "e2", VideoState.UPLOADING, null, 1.4, "2026-12-14T04:00:00Z", playable = 120.0),
            row("d", null, VideoState.PACKAGING, "rewinding", null, "2026-12-14T04:00:00Z"),
        )
        assertEquals(
            mapOf(
                "e1" to VideoProcessing(VideoState.PACKAGING, ProcessingStage.ENCODING, 0.61f),
                "e2" to
                    VideoProcessing(VideoState.UPLOADING, null, 1f, playableSeconds = 120.0, durationSeconds = 2_640.0),
                null to VideoProcessing(VideoState.PACKAGING, ProcessingStage.UNKNOWN, null),
            ),
            rows.latestBySlot().mapValues { (_, row) -> row.toVideoProcessing() },
        )
    }

    @Test
    fun playsOnceTheStartOfALivePackageIsPublished() {
        assertEquals(false, VideoProcessing(VideoState.UPLOADING, null, 0.2f).playable)
        assertEquals(true, VideoProcessing(VideoState.UPLOADING, null, 0.2f, playableSeconds = 12.0).playable)
        assertEquals(true, VideoProcessing(VideoState.PACKAGING, null, null, playableSeconds = 12.0).playable)
        assertEquals(false, VideoProcessing(VideoState.FAILED, null, null, playableSeconds = 12.0).playable)
    }
}
