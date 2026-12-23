package quay.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline
import kotlin.time.Instant

@JvmInline
value class TitleId(val value: String)

@JvmInline
value class EpisodeId(val value: String)

@JvmInline
value class VideoId(val value: String)

@JvmInline
value class ProfileId(val value: String)

@JvmInline
value class PersonId(val value: String)

@JvmInline
value class TokenId(val value: String)

/**
 * Localized text stored as JSONB in PostgreSQL (`{"de": "...", "en": "..."}`).
 * Resolves to the user's preferred language, falling back to the alternate language
 * and finally to [fallback] (typically the title's original title).
 */
@Serializable
data class LocalizedText(val de: String? = null, val en: String? = null) {
    fun resolve(preferredLanguage: String, fallback: String = ""): String {
        val primary = if (preferredLanguage.startsWith("de", ignoreCase = true)) de else en
        val secondary = if (preferredLanguage.startsWith("de", ignoreCase = true)) en else de
        return primary?.takeIf { it.isNotBlank() }
            ?: secondary?.takeIf { it.isNotBlank() }
            ?: fallback
    }
}

@Serializable
enum class TitleKind(val wireValue: String) {
    @SerialName("movie")
    MOVIE("movie"),

    @SerialName("show")
    SHOW("show"),

    UNKNOWN(""),
}

@Serializable
enum class VideoState(val wireValue: String) {
    @SerialName("uploading")
    UPLOADING("uploading"),

    @SerialName("queued")
    QUEUED("queued"),

    @SerialName("packaging")
    PACKAGING("packaging"),

    @SerialName("ready")
    READY("ready"),

    @SerialName("failed")
    FAILED("failed"),

    UNKNOWN(""),
}

@Serializable
data class VideoInfo(
    val codec: String,
    val width: Int,
    val height: Int,
    val hdr: Boolean = false,
    /** The kind of [hdr]: `hdr10`, `hlg` or [DOLBY_VISION]. */
    val hdrFormat: String? = null,
) {
    companion object {
        const val DOLBY_VISION = "dolby_vision"
    }
}

/** How many bytes the parts of a stored video take, added up by the server once the video is archived. */
@Serializable
data class VideoStorage(
    /** The full picture. */
    val video: Long = 0,
    /** The smaller rendition for weak connections. */
    val small: Long = 0,
    val stereo: Long = 0,
    val surround: Long = 0,
    val subtitles: Long = 0,
) {
    val total: Long get() = video + small + stereo + surround + subtitles

    operator fun plus(other: VideoStorage) = VideoStorage(
        video + other.video,
        small + other.small,
        stereo + other.stereo,
        surround + other.surround,
        subtitles + other.subtitles,
    )
}

@Serializable
data class Track(
    val language: String,
    val name: String? = null,
    val codec: String? = null,
    val group: String? = null,
    val channels: Int? = null,
    /** Whether it carries Dolby Atmos. */
    val atmos: Boolean = false,
    val default: Boolean = false,
    val forced: Boolean = false,
    val ocr: Boolean = false,
) {
    companion object {
        /** The [group] of the multichannel version of a track. */
        const val SURROUND = "surround"
    }
}

@Serializable
enum class MarkerKind(val wireValue: String) {
    @SerialName("intro")
    INTRO("intro"),

    @SerialName("recap")
    RECAP("recap"),

    @SerialName("outro")
    OUTRO("outro"),

    @SerialName("preview")
    PREVIEW("preview"),

    UNKNOWN(""),
}

@Serializable
enum class MarkerSource(val wireValue: String) {
    @SerialName("skipdb")
    SKIPDB("skipdb"),

    @SerialName("manual")
    MANUAL("manual"),

    UNKNOWN(""),
}

@Serializable
enum class CreditKind(val wireValue: String) {
    @SerialName("cast")
    CAST("cast"),

    @SerialName("guest")
    GUEST("guest"),

    @SerialName("director")
    DIRECTOR("director"),

    @SerialName("writer")
    WRITER("writer"),

    UNKNOWN(""),
}

@Serializable
enum class TokenKind(val wireValue: String) {
    @SerialName("session")
    SESSION("session"),

    @SerialName("api")
    API("api"),

    UNKNOWN(""),
}

data class TitleSummary(
    val id: TitleId,
    val kind: TitleKind,
    val name: LocalizedText,
    val originalTitle: String,
    val year: Int?,
    val poster: LocalizedText,
    val backdrop: String?,
    val logo: LocalizedText,
    val availableCount: Int,
    val slotCount: Int,
)

data class TitleDetail(
    val summary: TitleSummary,
    val tmdbId: Int,
    val imdbId: String?,
    val overview: LocalizedText,
    val tagline: LocalizedText,
    val genres: List<LocalizedText>,
    val runtimeMinutes: Int?,
    val status: String?,
)

data class WatchProgress(
    val id: String,
    val profileId: ProfileId,
    val titleId: TitleId,
    val episodeId: EpisodeId?,
    val positionSeconds: Double,
    val durationSeconds: Double?,
    val watched: Boolean,
    val updatedAt: Instant,
)
