package quay.data.db

import androidx.room3.ColumnTypeConverter
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import quay.data.model.LocalizedText
import quay.data.model.MarkerKind
import quay.data.model.MarkerSource
import quay.data.model.TitleKind
import quay.data.model.Track
import quay.data.model.VideoInfo
import quay.data.model.VideoState
import quay.data.model.VideoStorage
import kotlin.time.Instant

private val dbJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

private val localizedTexts = ListSerializer(LocalizedText.serializer())
private val tracks = ListSerializer(Track.serializer())

/** How the Room tables' columns read as the app's types. An enum value this app version doesn't know is `UNKNOWN`. */
internal object Converters {
    @ColumnTypeConverter
    fun instant(epochMillis: Long): Instant = Instant.fromEpochMilliseconds(epochMillis)

    @ColumnTypeConverter
    fun epochMillis(instant: Instant): Long = instant.toEpochMilliseconds()

    @ColumnTypeConverter
    fun localizedText(json: String): LocalizedText = dbJson.decodeFromString(LocalizedText.serializer(), json)

    @ColumnTypeConverter
    fun json(text: LocalizedText): String = dbJson.encodeToString(LocalizedText.serializer(), text)

    @ColumnTypeConverter
    fun localizedTexts(json: String): List<LocalizedText> = dbJson.decodeFromString(localizedTexts, json)

    @ColumnTypeConverter
    fun json(texts: List<LocalizedText>): String = dbJson.encodeToString(localizedTexts, texts)

    /** Stream metadata is a nicety (the player's first window shape); a row it can't read keeps working. */
    @ColumnTypeConverter
    fun videoInfo(json: String): VideoInfo = runCatching { dbJson.decodeFromString(VideoInfo.serializer(), json) }
        .getOrDefault(VideoInfo(codec = "", width = 0, height = 0))

    @ColumnTypeConverter
    fun json(info: VideoInfo): String = dbJson.encodeToString(VideoInfo.serializer(), info)

    @ColumnTypeConverter
    fun tracks(json: String): List<Track> = dbJson.decodeFromString(tracks, json)

    @ColumnTypeConverter
    fun tracksJson(list: List<Track>): String = dbJson.encodeToString(tracks, list)

    /** Sizes are a nicety as well: a row they can't be read from counts as not added up yet. */
    @ColumnTypeConverter
    fun videoStorage(json: String): VideoStorage =
        runCatching { dbJson.decodeFromString(VideoStorage.serializer(), json) }.getOrDefault(VideoStorage())

    @ColumnTypeConverter
    fun json(storage: VideoStorage): String = dbJson.encodeToString(VideoStorage.serializer(), storage)

    @ColumnTypeConverter
    fun titleKind(wire: String): TitleKind = TitleKind.entries.firstOrNull { it.wireValue == wire } ?: TitleKind.UNKNOWN

    @ColumnTypeConverter
    fun wire(kind: TitleKind): String = kind.wireValue

    @ColumnTypeConverter
    fun videoState(wire: String): VideoState =
        VideoState.entries.firstOrNull { it.wireValue == wire } ?: VideoState.UNKNOWN

    @ColumnTypeConverter
    fun wire(state: VideoState): String = state.wireValue

    @ColumnTypeConverter
    fun markerKind(wire: String): MarkerKind =
        MarkerKind.entries.firstOrNull { it.wireValue == wire } ?: MarkerKind.UNKNOWN

    @ColumnTypeConverter
    fun wire(kind: MarkerKind): String = kind.wireValue

    @ColumnTypeConverter
    fun markerSource(wire: String): MarkerSource =
        MarkerSource.entries.firstOrNull { it.wireValue == wire } ?: MarkerSource.UNKNOWN

    @ColumnTypeConverter
    fun wire(source: MarkerSource): String = source.wireValue
}
