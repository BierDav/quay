package quay.data

import com.powersync.ExperimentalPowerSyncAPI
import com.powersync.sync.SyncClientConfiguration
import com.powersync.sync.SyncOptions
import com.powersync.sync.configureSyncHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.milliseconds

/**
 * A PowerSync service with one bucket of made-up rows. Each connection gets what changed since the client's last one
 * as a single checkpoint and then ends, so the client comes back for later changes by itself.
 */
@OptIn(ExperimentalPowerSyncAPI::class)
internal class FakeSyncServer {
    private class Operation(val table: String, val id: String, val data: JsonObject?)

    private val operations = mutableListOf<Operation>()
    private var bucket = "library"

    private val client = HttpClient(
        MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/write-checkpoint2.json") -> respond(
                    """{"data":{"write_checkpoint":"${++writeCheckpoint}"}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )

                request.url.encodedPath.endsWith("/sync/stream") -> respond(
                    checkpoint(Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject),
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/x-ndjson"),
                )

                else -> respond("", HttpStatusCode.NotFound)
            }
        },
    ) { configureSyncHttpClient() }

    private var writeCheckpoint = 0L

    val options = SyncOptions(
        crudThrottle = 20.milliseconds,
        retryDelay = 50.milliseconds,
        clientConfiguration = SyncClientConfiguration.ExistingClient(client),
    )

    /** Adds a row, or replaces it. */
    @Synchronized
    fun put(table: String, id: String, vararg columns: Pair<String, Any?>) {
        operations += Operation(table, id, JsonObject(columns.associate { (name, value) -> name to value.toJson() }))
    }

    @Synchronized
    fun remove(table: String, id: String) {
        operations += Operation(table, id, null)
    }

    /** Has clients drop every row and load them all again, as after a change to the sync rules. */
    @Synchronized
    fun restart() {
        val rows = operations.associateBy { it.table to it.id }.values.filter { it.data != null }
        operations.clear()
        operations += rows
        bucket += "+"
    }

    fun close() = client.close()

    @Synchronized
    private fun checkpoint(request: JsonObject): String {
        val after = request["buckets"]?.jsonArray
            ?.firstOrNull { it.jsonObject.getValue("name").jsonPrimitive.content == bucket }
            ?.jsonObject?.getValue("after")?.jsonPrimitive?.content?.toInt() ?: 0
        return buildString {
            append("""{"checkpoint":{"last_op_id":"${operations.size}","write_checkpoint":"$writeCheckpoint",""")
            append(""""buckets":[{"bucket":"$bucket","count":${operations.size},"checksum":0,"priority":3}]}}""")
            append('\n')
            operations.withIndex().drop(after).chunked(ROWS_PER_LINE).forEach { rows ->
                append("""{"data":{"bucket":"$bucket","data":[""")
                rows.joinTo(this) { (index, row) ->
                    val change = if (row.data == null) {
                        """"op":"REMOVE""""
                    } else {
                        """"op":"PUT","data":${JsonPrimitive(row.data.toString())}"""
                    }
                    """{"op_id":"${index + 1}","object_type":"${row.table}","object_id":"${row.id}",""" +
                        """"checksum":0,$change}"""
                }
                append("]}}\n")
            }
            append("""{"checkpoint_complete":{"last_op_id":"${operations.size}"}}""")
            append('\n')
        }
    }

    private fun Any?.toJson() = when (this) {
        null -> JsonPrimitive(null as String?)
        is Number -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(if (this) 1 else 0)
        else -> JsonPrimitive(toString())
    }

    private companion object {
        const val ROWS_PER_LINE = 1_000
    }
}

/** Puts a small made-up library: [films] films and [shows] shows with two seasons of three episodes, all playable. */
internal fun FakeSyncServer.putLibrary(films: Int, shows: Int) {
    repeat(films) { n ->
        putTitle("film-$n", "movie", n, "Film Number $n")
        put(
            "videos",
            "film-$n-video",
            "title_id" to "film-$n",
            "state" to "ready",
            "size_bytes" to 5_000_000_000,
            "duration_seconds" to 6000.5,
            "video" to VIDEO,
            "audio" to """[{"language":"de","group":"surround","channels":6,"atmos":true}]""",
            "storage" to """{"video":4000000000,"small":300000000,"surround":50000000}""",
        )
    }
    repeat(shows) { n ->
        val show = "show-$n"
        putTitle(show, "show", films + n, "Show Number $n")
        for (season in 1..2) {
            put("seasons", "$show-s$season", "title_id" to show, "number" to season)
            for (episode in 1..3) {
                val id = "$show-s${season}e$episode"
                put(
                    "episodes",
                    id,
                    "season_id" to "$show-s$season",
                    "title_id" to show,
                    "number" to episode,
                    "name" to """{"de":"Folge $episode","en":"Episode $episode"}""",
                    "runtime_minutes" to 42,
                )
                put(
                    "videos",
                    "$id-video",
                    "title_id" to show,
                    "episode_id" to id,
                    "state" to "ready",
                    "video" to VIDEO,
                )
                put(
                    "markers",
                    "$id-intro",
                    "video_id" to "$id-video",
                    "kind" to "intro",
                    "start_seconds" to 10.5,
                    "end_seconds" to 70.0,
                    "source" to "skipdb",
                    "updated_at" to "2026-12-01 08:00:00.123456+00",
                )
            }
        }
    }
}

private const val VIDEO = """{"codec":"hevc","width":3840,"height":2160,"hdr":true}"""

/** Puts a title, added [minute] minutes after the first. */
internal fun FakeSyncServer.putTitle(id: String, kind: String, minute: Int, name: String) {
    val at = "2026-12-${(1 + minute / 1440).twoDigits()} ${(minute / 60 % 24).twoDigits()}:${(minute % 60).twoDigits()}"
    put(
        "titles",
        id,
        "kind" to kind,
        "tmdb_id" to minute + 1,
        "original_title" to name,
        "original_language" to "en",
        "name" to """{"de":"$name (de)","en":"$name"}""",
        "overview" to """{"de":"Eine erfundene Geschichte über $name.","en":"A made-up story about $name."}""",
        "tagline" to "{}",
        "genres" to """[{"de":"Drama","en":"Drama"}]""",
        "year" to 1980 + minute % 45,
        "runtime_minutes" to 100,
        "poster" to """{"en":"/poster-$id.jpg"}""",
        "backdrop" to "/backdrop-$id.jpg",
        "logo" to "{}",
        "status" to "Released",
        "fetched_at" to "$at:00.123456+00",
        "added_at" to "$at:00.123456+00",
        "updated_at" to "$at:00.123456+00",
    )
}

private fun Int.twoDigits() = toString().padStart(2, '0')
