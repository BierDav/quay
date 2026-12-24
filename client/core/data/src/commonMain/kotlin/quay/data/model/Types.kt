package quay.data.model

import androidx.room3.DatabaseView
import androidx.room3.Embedded
import androidx.room3.Relation
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import quay.data.db.WatchProgress
import kotlin.jvm.JvmInline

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

/** A title of the library as its card shows it, with how much of it can be played. */
@DatabaseView(
    viewName = "quay_title_summaries",
    value = """
        SELECT
            t.id, t.kind, t.name, t.original_title AS originalTitle, t.year, t.poster, t.backdrop, t.logo,
            (SELECT count(*) FROM quay_videos v WHERE v.title_id = t.id AND v.state = 'ready') AS availableCount,
            CASE
                WHEN t.kind = 'movie' THEN 1
                ELSE (SELECT count(*) FROM quay_episodes e WHERE e.title_id = t.id)
            END AS slotCount
        FROM quay_titles t
    """,
)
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
    @Embedded val summary: TitleSummary,
    val tmdbId: Int,
    val imdbId: String?,
    val overview: LocalizedText,
    val tagline: LocalizedText,
    val genres: List<LocalizedText>,
    val runtimeMinutes: Int?,
    val status: String?,
)

/** An episode of a show with the video that plays it, if there is one. */
@DatabaseView(
    viewName = "quay_show_episodes",
    value = """
        SELECT
            e.id, e.title_id AS titleId, s.number AS seasonNumber, e.number AS episodeNumber, e.name, e.still,
            e.air_date AS airDate, e.runtime_minutes AS runtimeMinutes, v.id AS videoId, 0 AS live
        FROM quay_episodes e
        JOIN quay_seasons s ON s.id = e.season_id
        LEFT JOIN quay_videos v ON v.episode_id = e.id AND v.title_id = e.title_id AND v.state = 'ready'
    """,
)
data class ShowEpisode(
    val id: EpisodeId,
    val titleId: TitleId,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val name: LocalizedText,
    val still: String?,
    val airDate: String?,
    val runtimeMinutes: Int?,
    val videoId: VideoId?,
    /** Whether the video is still being made; only a running app knows, so no stored row says so. */
    val live: Boolean,
)

/** A video of a title that can be played: the film itself, or one of a show's episodes. */
data class PlayableVideo(
    val id: VideoId,
    val episodeId: EpisodeId?,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    val episodeName: LocalizedText?,
    /** As [ShowEpisode.live]. */
    val live: Boolean,
)

/** A video with what the player and the downloads show of its title and episode. */
data class VideoDetail(
    val id: VideoId,
    val titleId: TitleId,
    val titleName: LocalizedText,
    val originalTitle: String,
    val backdrop: String?,
    val poster: LocalizedText,
    val episodeId: EpisodeId?,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    val episodeName: LocalizedText?,
    val still: String?,
    val video: VideoInfo?,
)

/** A title's artwork, with the [still] of the episode asked for. */
data class TitleArtwork(val backdrop: String?, val still: String?)

/** A library title a search found, and where TMDB's catalog has it. */
data class FoundTitle(@Embedded val summary: TitleSummary, val tmdbId: Int)

/** Where a library title is found in TMDB's catalog. */
data class CatalogKey(val id: TitleId, val kind: TitleKind, val tmdbId: Int)

/** A title the profile watched some of, with what is needed to tell where to go on. */
data class StartedTitle(
    @Embedded val title: TitleSummary,
    @Relation(parentColumns = ["id"], entityColumns = ["title_id"])
    val progress: List<WatchProgress>,
    /** A show's episodes, in no particular order; a film has none. */
    @Relation(entity = ShowEpisode::class, parentColumns = ["id"], entityColumns = ["titleId"])
    val episodes: List<StartedEpisode>,
)

/** What [StartedTitle] needs of a [ShowEpisode]. */
data class StartedEpisode(
    val id: EpisodeId,
    val titleId: TitleId,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val name: LocalizedText,
    val videoId: VideoId?,
)
