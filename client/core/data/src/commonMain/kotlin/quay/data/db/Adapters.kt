package quay.data.db

import app.cash.sqldelight.ColumnAdapter
import app.cash.sqldelight.db.SqlDriver
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import quay.data.model.LocalizedText
import quay.data.model.MarkerKind
import quay.data.model.MarkerSource
import quay.data.model.TitleKind
import quay.data.model.Track
import quay.data.model.VideoInfo
import quay.data.model.VideoStorage
import quay.data.model.VideoState
import kotlin.time.Instant

private val dbJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

private val SHORT_OFFSET_RE = Regex("""([+-]\d{2})$""")
private val COMPACT_OFFSET_RE = Regex("""([+-]\d{2})(\d{2})$""")

internal object InstantAdapter : ColumnAdapter<Instant, String> {
    override fun decode(databaseValue: String): Instant = Instant.parse(normalizeTimestamp(databaseValue))

    override fun encode(value: Instant): String = value.toString()

    /**
     * Normalizes PostgreSQL `pgoutput` / `TIMESTAMPTZ::text` strings (e.g.
     * `"2026-12-13 04:00:00.123456+00"` or `"2026-12-13 04:00:00-05"`) into
     * RFC 3339 timestamps accepted by [Instant.parse].
     */
    internal fun normalizeTimestamp(raw: String): String {
        val trimmed = raw.trim()
        val withT = if (trimmed.length >= 11 && trimmed[10] == ' ') {
            trimmed.replaceRange(10, 11, "T")
        } else {
            trimmed
        }
        return when {
            SHORT_OFFSET_RE.containsMatchIn(withT) -> "$withT:00"

            COMPACT_OFFSET_RE.containsMatchIn(withT) ->
                COMPACT_OFFSET_RE.replace(withT) { "${it.groupValues[1]}:${it.groupValues[2]}" }

            else -> withT
        }
    }
}

internal fun <T : Any> jsonAdapter(serializer: KSerializer<T>): ColumnAdapter<T, String> =
    object : ColumnAdapter<T, String> {
        override fun decode(databaseValue: String): T = dbJson.decodeFromString(serializer, databaseValue)

        override fun encode(value: T): String = dbJson.encodeToString(serializer, value)
    }

internal inline fun <reified E : Enum<E>> wireEnumAdapter(
    crossinline wireOf: (E) -> String,
    fallback: E,
): ColumnAdapter<E, String> = object : ColumnAdapter<E, String> {
    private val byWire = enumValues<E>().associateBy { wireOf(it) }

    override fun decode(databaseValue: String): E = byWire[databaseValue] ?: fallback

    override fun encode(value: E): String = wireOf(value)
}

private val localizedTextAdapter = jsonAdapter(LocalizedText.serializer())
private val localizedTextListAdapter = jsonAdapter(ListSerializer(LocalizedText.serializer()))
private val trackListAdapter = jsonAdapter(ListSerializer(Track.serializer()))

/** Stream metadata is a nicety (the player's first window shape); a row it can't read keeps working. */
private val videoInfoAdapter = object : ColumnAdapter<VideoInfo, String> {
    private val json = jsonAdapter(VideoInfo.serializer())

    override fun decode(databaseValue: String): VideoInfo =
        runCatching { json.decode(databaseValue) }.getOrDefault(VideoInfo(codec = "", width = 0, height = 0))

    override fun encode(value: VideoInfo): String = json.encode(value)
}

/** Sizes are a nicety as well: a row they can't be read from counts as not added up yet. */
private val videoStorageAdapter = object : ColumnAdapter<VideoStorage, String> {
    private val json = jsonAdapter(VideoStorage.serializer())

    override fun decode(databaseValue: String): VideoStorage =
        runCatching { json.decode(databaseValue) }.getOrDefault(VideoStorage())

    override fun encode(value: VideoStorage): String = json.encode(value)
}

fun createQuayDatabase(driver: SqlDriver): QuayDatabase = QuayDatabase(
    driver = driver,
    episodesAdapter = Episodes.Adapter(
        nameAdapter = localizedTextAdapter,
        overviewAdapter = localizedTextAdapter,
        created_atAdapter = InstantAdapter,
        updated_atAdapter = InstantAdapter,
    ),
    markersAdapter = Markers.Adapter(
        kindAdapter = wireEnumAdapter(MarkerKind::wireValue, MarkerKind.UNKNOWN),
        sourceAdapter = wireEnumAdapter(MarkerSource::wireValue, MarkerSource.UNKNOWN),
        created_atAdapter = InstantAdapter,
        updated_atAdapter = InstantAdapter,
    ),
    profilesAdapter = Profiles.Adapter(
        created_atAdapter = InstantAdapter,
        updated_atAdapter = InstantAdapter,
    ),
    progressAdapter = Progress.Adapter(
        duration_updated_atAdapter = InstantAdapter,
        created_atAdapter = InstantAdapter,
        updated_atAdapter = InstantAdapter,
    ),
    title_preferencesAdapter = Title_preferences.Adapter(
        created_atAdapter = InstantAdapter,
        updated_atAdapter = InstantAdapter,
    ),
    titlesAdapter = Titles.Adapter(
        kindAdapter = wireEnumAdapter(TitleKind::wireValue, TitleKind.UNKNOWN),
        nameAdapter = localizedTextAdapter,
        overviewAdapter = localizedTextAdapter,
        taglineAdapter = localizedTextAdapter,
        genresAdapter = localizedTextListAdapter,
        posterAdapter = localizedTextAdapter,
        logoAdapter = localizedTextAdapter,
        fetched_atAdapter = InstantAdapter,
        added_atAdapter = InstantAdapter,
        updated_atAdapter = InstantAdapter,
    ),
    videosAdapter = Videos.Adapter(
        stateAdapter = wireEnumAdapter(VideoState::wireValue, VideoState.UNKNOWN),
        videoAdapter = videoInfoAdapter,
        audioAdapter = trackListAdapter,
        subtitlesAdapter = trackListAdapter,
        storageAdapter = videoStorageAdapter,
        created_atAdapter = InstantAdapter,
        updated_atAdapter = InstantAdapter,
    ),
)
