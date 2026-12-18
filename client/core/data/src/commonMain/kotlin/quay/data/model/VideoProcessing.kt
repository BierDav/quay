package quay.data.model

import quay.data.db.SelectProcessingForTitle

/** The step a packaging job is in, as the server names it (`video_processing.stage`). */
enum class ProcessingStage(val wireValue: String) {
    PROBING("probing"),
    PACKAGING("packaging"),
    ENCODING("encoding"),
    ANALYZING("analyzing"),
    PUBLISHING("publishing"),
    UNKNOWN(""),
    ;

    companion object {
        /** The stage named [value]; [UNKNOWN] for one this app does not know yet, null for none. */
        fun fromWire(value: String?): ProcessingStage? = value?.let { wire ->
            entries.firstOrNull { it.wireValue == wire } ?: UNKNOWN
        }
    }
}

/**
 * Where a video that is not ready yet is, from the moment its upload starts: what an episode row or a film's page
 * shows until the video is ready. [progress] runs from 0 to 1 through the upload or the current [stage], and is null
 * while unknown. A video packaged while it uploads can play its first [playableSeconds] (of [durationSeconds])
 * before it is ready.
 */
data class VideoProcessing(
    val state: VideoState,
    val stage: ProcessingStage?,
    val progress: Float?,
    val playableSeconds: Double? = null,
    val durationSeconds: Double? = null,
) {
    /** Whether the start of the video plays already, while the rest is still on its way. */
    val playable: Boolean
        get() = (state == VideoState.UPLOADING || state == VideoState.PACKAGING) && (playableSeconds ?: 0.0) > 0.0
}

/**
 * The newest video on its way per slot, keyed by episode id (null for a film), so a new upload of an episode takes
 * the place of an earlier one that failed.
 */
fun List<SelectProcessingForTitle>.latestBySlot(): Map<String?, VideoProcessing> = groupBy { it.episode_id }
    .mapValues { (_, rows) ->
        val row = rows.maxWith(compareBy({ it.created_at }, { it.id }))
        VideoProcessing(
            state = row.state,
            stage = ProcessingStage.fromWire(row.stage),
            progress = row.progress?.toFloat()?.coerceIn(0f, 1f),
            playableSeconds = row.playable_seconds,
            durationSeconds = row.duration_seconds,
        )
    }
