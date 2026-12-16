package quay.data.model

import quay.data.db.SelectProcessingForTitle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class VideoProcessingTest {
    private fun row(id: String, episodeId: String?, state: VideoState, stage: String?, progress: Double?, at: String) =
        SelectProcessingForTitle(id, episodeId, state, stage, progress, Instant.parse(at))

    @Test
    fun keepsTheNewestVideoOfEachSlot() {
        val rows = listOf(
            row("a", "e1", VideoState.FAILED, null, null, "2026-12-13T04:00:00Z"),
            row("b", "e1", VideoState.PACKAGING, "encoding", 0.61, "2026-12-14T04:00:00Z"),
            row("c", "e2", VideoState.UPLOADING, null, 1.4, "2026-12-14T04:00:00Z"),
            row("d", null, VideoState.PACKAGING, "rewinding", null, "2026-12-14T04:00:00Z"),
        )
        assertEquals(
            mapOf(
                "e1" to VideoProcessing(VideoState.PACKAGING, ProcessingStage.ENCODING, 0.61f),
                "e2" to VideoProcessing(VideoState.UPLOADING, null, 1f),
                null to VideoProcessing(VideoState.PACKAGING, ProcessingStage.UNKNOWN, null),
            ),
            rows.latestBySlot(),
        )
    }
}
