package quay.data.video

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import quay.api.QuayApiClient
import quay.api.generated.apis.VideosApi.KindContributeVideoMarker
import quay.api.generated.apis.VideosApi.KindDeleteVideoMarker
import quay.api.generated.apis.VideosApi.KindPutVideoMarker
import quay.api.generated.models.ContributionOutputBody
import quay.api.generated.models.MarkerInterval
import quay.data.db.QuayDatabase
import quay.data.db.SelectSkips
import quay.data.model.MarkerKind
import quay.data.model.MarkerSource

/** A part of a video to skip, from [startMs] until [endMs]; [manual] when someone set it by hand, not SkipDB. */
data class VideoSkip(val kind: MarkerKind, val startMs: Long, val endMs: Long, val manual: Boolean) {
    operator fun contains(positionMs: Long): Boolean = positionMs in startMs until endMs
}

/** What came of contributing a skip to SkipDB. */
sealed interface SkipContribution {
    /** SkipDB has it: for everyone now, or [pending] until one of its moderators approved it. */
    data class Accepted(val pending: Boolean) : SkipContribution

    /** SkipDB or the server refused it and said why; [reason] is null when neither could be reached. */
    data class Refused(val reason: String?) : SkipContribution
}

/**
 * The parts of videos to skip: their intros, recaps, credits and previews. SkipDB's reach the server, and sync brings
 * them into [database]; what is set by hand goes to the server ([api]; none while signed out) and counts here at once,
 * until sync brings it back.
 */
class VideoSkips internal constructor(private val database: QuayDatabase, private val api: QuayApiClient?) {
    private data class Slot(val videoId: String, val kind: MarkerKind)

    /** What was set here for a [Slot] (null: removed), which counts while its synced row is still the one [over]. */
    private class Edit(val skip: VideoSkip?, val over: SelectSkips?)

    private val edits = MutableStateFlow(emptyMap<Slot, Edit>())

    private fun synced(videoId: String) = database.markersQueries.selectSkips(videoId)

    /** The skips of [videoId], in the order they come. */
    fun of(videoId: String): Flow<List<VideoSkip>> = synced(videoId).asFlow()
        .mapToList(Dispatchers.Default)
        .combine(edits) { rows, made ->
            val byKind = rows.associateBy { it.kind }
            KINDS.mapNotNull { kind ->
                val row = byKind[kind]
                val slot = Slot(videoId, kind)
                val edit = made[slot]
                if (edit != null && edit.over == row) return@mapNotNull edit.skip
                // Sync went on from there. Should it come back to what it was, that is news and not this edit's.
                if (edit != null) edits.update { if (it[slot] === edit) it - slot else it }
                row?.skip()
            }.sortedBy { it.startMs }
        }
        .distinctUntilChanged()

    /**
     * How long skips of [kind] are in the show's episodes nearest to [videoId]'s, in milliseconds: the intro of the
     * next one over is as long as this one's more often than not. Null for a film, or without one to go by.
     */
    suspend fun usualLengthMs(videoId: String, kind: MarkerKind): Long? = withContext(Dispatchers.Default) {
        database.markersQueries.selectSkipLengths(videoId, kind).awaitAsList().firstOrNull()?.millis()
    }

    /** Whether the server passes skips on to SkipDB; it needs a SkipDB key for that. */
    suspend fun canContribute(): Boolean = asking(false) { client ->
        client.system.getClientConfig().let { it.success && it.body().skipContributions == true }
    }

    /** Sets [skip] for [videoId], for everyone on the server; false when the server did not take it. */
    suspend fun save(videoId: String, skip: VideoSkip): Boolean = edit(videoId, skip.kind, skip.copy(manual = true)) {
        val interval = MarkerInterval(startSeconds = skip.startMs / MILLIS, endSeconds = skip.endMs / MILLIS)
        it.videos.putVideoMarker(videoId, KindPutVideoMarker.valueOf(skip.kind.name), interval).success
    }

    /** Removes the skip of [kind] set by hand for [videoId]; SkipDB's comes back later, if it has one. */
    suspend fun remove(videoId: String, kind: MarkerKind): Boolean = edit(videoId, kind, null) {
        it.videos.deleteVideoMarker(videoId, KindDeleteVideoMarker.valueOf(kind.name)).success
    }

    /** Contributes the skip of [kind] set by hand for [videoId] ([save]) to SkipDB, for everyone who uses it. */
    suspend fun contribute(videoId: String, kind: MarkerKind): SkipContribution =
        asking(SkipContribution.Refused(null)) { client ->
            val answer = client.videos.contributeVideoMarker(videoId, KindContributeVideoMarker.valueOf(kind.name))
            if (answer.success) {
                SkipContribution.Accepted(pending = answer.body().status == ContributionOutputBody.Status.PENDING)
            } else {
                val problem = QuayApiClient.parseProblemDetails(answer.response.bodyAsText())
                SkipContribution.Refused(problem?.detail)
            }
        }

    private suspend fun edit(
        videoId: String,
        kind: MarkerKind,
        skip: VideoSkip?,
        request: suspend (QuayApiClient) -> Boolean,
    ): Boolean {
        val over = synced(videoId).asFlow().mapToList(Dispatchers.Default).first().firstOrNull { it.kind == kind }
        val saved = asking(false, request)
        if (saved) edits.update { it + (Slot(videoId, kind) to Edit(skip, over)) }
        return saved
    }

    /** What the server answers to [request], or [otherwise] while signed out or when it can't be reached. */
    private suspend fun <T> asking(otherwise: T, request: suspend (QuayApiClient) -> T): T = try {
        api?.let { request(it) } ?: otherwise
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        otherwise
    }

    private fun SelectSkips.skip() =
        VideoSkip(kind, start_seconds.millis(), end_seconds.millis(), source == MarkerSource.MANUAL)

    companion object {
        /** The kinds of skips there are; not one a newer server may have that this app does not know. */
        val KINDS: List<MarkerKind> = MarkerKind.entries - MarkerKind.UNKNOWN

        private const val MILLIS = 1_000.0

        private fun Double.millis(): Long = (this * MILLIS).toLong().coerceAtLeast(0)
    }
}
