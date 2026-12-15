package quay.ui.shared.screens

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RemoveDone
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.HeroItemDTO
import quay.api.generated.models.PutTitlePreferenceInputBody
import quay.data.model.EpisodeId
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.card_add_to_watchlist
import quay.ui.resources.card_mark_unwatched
import quay.ui.resources.card_mark_watched
import quay.ui.resources.card_open_details
import quay.ui.resources.card_play
import quay.ui.resources.card_play_from_start
import quay.ui.resources.card_remove_from_watchlist
import quay.ui.resources.card_resume
import quay.ui.shared.IoDispatcher
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.titleArtworkUrl
import quay.ui.shared.tmdbArtworkUrl
import kotlin.time.Clock

/** A title a card shows: one in the library, a catalog suggestion, or a featured hero item. */
internal sealed interface TitleRef {
    data class Library(val titleId: String) : TitleRef

    data class Catalog(val item: CatalogItemDTO) : TitleRef

    data class Hero(val item: HeroItemDTO) : TitleRef
}

/** The profile's watchlist, watched and rating state for one title. */
@Immutable
internal data class TitlePreference(
    val watchlisted: Boolean = false,
    val watched: Boolean = false,
    val rating: Int? = null,
)

/**
 * What a card's secondary actions do. Reads are backed by snapshot state, so a card's menu follows the profile's
 * synced preferences while it is composed; writes go through the same API calls as the title page's buttons.
 */
internal interface TitleActions {
    /** The library title [ref] stands for, or null when a catalog suggestion is not in the library yet. */
    fun libraryId(ref: TitleRef): String?

    /** False until the profile's preferences were first read; writing before then could reset a rating. */
    val preferencesLoaded: Boolean

    fun preference(titleId: String): TitlePreference?

    fun open(ref: TitleRef)

    /** Plays [ref] where it was left off, or from the start when [fromStart]. */
    fun play(ref: TitleRef, name: String, fromStart: Boolean)

    fun setWatchlisted(ref: TitleRef, watchlisted: Boolean)

    fun setWatched(ref: TitleRef, watched: Boolean)

    fun setEpisodeWatched(titleId: String, episodeId: String, watched: Boolean)
}

@Suppress("CompositionLocalAllowlist") // Every card on Home, Search, categories and title pages offers the same
// actions, many shelves deep; threading them through each shelf would put them in every row's signature.
internal val LocalTitleActions = staticCompositionLocalOf<TitleActions?> { null }

/** Gives the cards in [content] their secondary actions, against [store]'s profile; none without a [store]. */
@Composable
internal fun ProvideTitleActions(
    store: ProfileSyncStore?,
    platform: QuayPlatformBridge,
    onOpenTitle: (String) -> Unit,
    content: @Composable () -> Unit,
) {
    if (store == null) {
        content()
        return
    }
    val scope = rememberCoroutineScope()
    val writer = remember(store, platform) {
        TitlePreferenceWriter { titleId, preference -> saveTitlePreference(platform, titleId, preference) }
    }
    val preferences = remember(store, writer) {
        store.session.database.preferencesQueries.selectAllForProfile(store.profileId.value)
            .asFlow()
            .mapToList(IoDispatcher)
            .map { rows ->
                rows.associate { it.title_id to TitlePreference(it.watchlisted, it.watched, it.rating?.toInt()) }
            }
            .onEach(writer::reconcile)
    }.collectAsStateWithLifecycle(initialValue = null)
    val libraryIds = remember(store) {
        store.session.database.titlesQueries.selectLibraryTmdbIds()
            .asFlow()
            .mapToList(IoDispatcher)
            .map { rows -> rows.associate { TmdbKey(it.kind == TitleKind.SHOW, it.tmdb_id.toInt()) to it.id } }
    }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val openTitle by rememberUpdatedState(onOpenTitle)
    val actions = remember(store, platform, scope) {
        StoreTitleActions(store, platform, scope, { openTitle(it) }, preferences, libraryIds, writer)
    }
    CompositionLocalProvider(LocalTitleActions provides actions, content = content)
}

private data class TmdbKey(val show: Boolean, val tmdbId: Int)

private class StoreTitleActions(
    private val store: ProfileSyncStore,
    private val platform: QuayPlatformBridge,
    private val scope: CoroutineScope,
    private val onOpenTitle: (String) -> Unit,
    private val preferences: State<Map<String, TitlePreference>?>,
    private val libraryIds: State<Map<TmdbKey, String>>,
    private val writer: TitlePreferenceWriter,
) : TitleActions {
    override fun libraryId(ref: TitleRef): String? = when (ref) {
        is TitleRef.Library -> ref.titleId

        is TitleRef.Catalog -> libraryIds.value[TmdbKey(ref.item.kind == CatalogItemDTO.Kind.SHOW, ref.item.tmdbId)]

        is TitleRef.Hero ->
            ref.item.titleId
                ?: libraryIds.value[TmdbKey(ref.item.kind == HeroItemDTO.Kind.SHOW, ref.item.tmdbId)]
    }

    override val preferencesLoaded: Boolean get() = preferences.value != null

    override fun preference(titleId: String): TitlePreference? =
        writer.current(titleId, preferences.value?.get(titleId))

    /** The library title for [ref], adding a catalog suggestion to the library first, as opening it does. */
    private suspend fun resolve(ref: TitleRef): String? = libraryId(ref) ?: when (ref) {
        is TitleRef.Library -> ref.titleId
        is TitleRef.Catalog -> importCatalogItem(platform, ref.item)
        is TitleRef.Hero -> resolveHeroTitleId(platform, ref.item)
    }

    override fun open(ref: TitleRef) {
        scope.launch { resolve(ref)?.let(onOpenTitle) }
    }

    override fun play(ref: TitleRef, name: String, fromStart: Boolean) {
        scope.launch {
            val request = if (ref is TitleRef.Hero) {
                resolveHeroPlayback(store, ref.item)
            } else {
                resolve(ref)?.let { resolveTitlePlayback(store, it, name) }
            } ?: return@launch
            platform.play(if (fromStart) request.copy(startPositionSeconds = 0.0) else request)
        }
    }

    override fun setWatchlisted(ref: TitleRef, watchlisted: Boolean) = update(ref) {
        it.copy(watchlisted = watchlisted)
    }

    override fun setWatched(ref: TitleRef, watched: Boolean) = update(ref) { it.copy(watched = watched) }

    private fun update(ref: TitleRef, change: (TitlePreference) -> TitlePreference) {
        scope.launch {
            val titleId = resolve(ref) ?: return@launch
            writer.update(titleId, synced = { preferences.value?.get(titleId) }, change)
        }
    }

    override fun setEpisodeWatched(titleId: String, episodeId: String, watched: Boolean) {
        scope.launch {
            OfflineFirstProgressRepository(store.session.database, IoDispatcher).saveProgress(
                profileId = store.profileId,
                titleId = TitleId(titleId),
                episodeId = EpisodeId(episodeId),
                positionSeconds = 0.0,
                durationSeconds = null,
                watched = watched,
                now = Clock.System.now(),
            )
        }
    }
}

/**
 * Writes a title's preferences one at a time. The PUT replaces watchlist, watched and rating together, so each
 * write starts from the last one the server accepted until sync brings that state back; otherwise a second quick
 * action would start from the stale synced row and undo the first.
 */
internal class TitlePreferenceWriter(
    private val put: suspend (titleId: String, preference: TitlePreference) -> TitlePreference?,
) {
    private val locks = mutableMapOf<String, Mutex>()
    private val accepted = mutableStateMapOf<String, Accepted>()

    /**
     * The writes the server accepted for a title while sync lagged: [synced] is what sync showed before the first
     * of them, [ours] every state they produced, the newest last.
     */
    private class Accepted(val synced: TitlePreference?, val ours: List<TitlePreference>)

    /** What a title's preference is now: the last accepted write while sync still lags behind it, else [synced]. */
    fun current(titleId: String, synced: TitlePreference?): TitlePreference? = accepted[titleId]?.ours?.last() ?: synced

    /** Applies [change] to the current preference of [titleId] and writes it, after any write still in flight. */
    suspend fun update(titleId: String, synced: () -> TitlePreference?, change: (TitlePreference) -> TitlePreference) {
        locks.getOrPut(titleId) { Mutex() }.withLock {
            val before = synced()
            val next = change(current(titleId, before) ?: TitlePreference())
            put(titleId, next)?.let { done ->
                val pending = accepted[titleId]
                accepted[titleId] = Accepted(pending?.synced ?: before, pending?.ours.orEmpty() + done)
            }
        }
    }

    /**
     * Forgets accepted writes once sync has caught up with the newest of them, or once sync shows a state none of
     * them produced: someone else changed the title since, and the synced row is the truth again.
     */
    fun reconcile(synced: Map<String, TitlePreference>) {
        accepted.entries
            .filter { (titleId, pending) ->
                val now = synced[titleId]
                now == pending.ours.last() || (now != pending.synced && now !in pending.ours)
            }
            .map { it.key }
            .forEach(accepted::remove)
    }
}

/** Saves the profile's watchlist, watched and rating state for [titleId], as the title page's buttons do. */
internal suspend fun saveTitlePreference(
    platform: QuayPlatformBridge,
    titleId: String,
    watchlisted: Boolean,
    watched: Boolean,
    rating: Int?,
): TitlePreference? = runCatching {
    platform.withApi { api ->
        val response = api.progress.putTitlePreference(
            titleId,
            PutTitlePreferenceInputBody(watched = watched, watchlisted = watchlisted, rating = rating),
        )
        if (response.success) response.body() else null
    }
}.getOrNull()?.let { TitlePreference(it.watchlisted, it.watched, it.rating) }

internal suspend fun saveTitlePreference(
    platform: QuayPlatformBridge,
    titleId: String,
    preference: TitlePreference,
): TitlePreference? = saveTitlePreference(
    platform,
    titleId,
    preference.watchlisted,
    preference.watched,
    preference.rating,
)

/** What playing a library title starts: a show's next episode, or the film; null when nothing is playable. */
internal suspend fun resolveTitlePlayback(store: ProfileSyncStore, titleId: String, name: String): PlaybackRequest? =
    withContext(IoDispatcher) {
        val db = store.session.database
        val episodes = runCatching { db.titlesQueries.selectShowEpisodes(titleId).awaitAsList() }
            .getOrDefault(emptyList())
        if (episodes.isNotEmpty()) return@withContext resolveShowPlayback(store, titleId, name, episodes)
        val film = runCatching { db.titlesQueries.selectPlayableVideos(titleId).awaitAsList() }
            .getOrDefault(emptyList())
            .firstOrNull { it.episode_id == null }
            ?: return@withContext null
        PlaybackRequest(titleId, null, film.id, name, null)
    }

/**
 * The secondary actions of a card showing [ref]: play or resume it (and play from the start when [inProgress]),
 * open its page, and add it to or remove it from the watchlist and the watched titles. Empty when no screen
 * provides [LocalTitleActions].
 */
@Composable
internal fun titleCardActions(ref: TitleRef, name: String, playable: Boolean, inProgress: Boolean): List<CardAction> {
    val actions = LocalTitleActions.current ?: return emptyList()
    val preference = actions.libraryId(ref)?.let(actions::preference) ?: TitlePreference()
    val play = quayString(if (inProgress) Res.string.card_resume else Res.string.card_play)
    val playFromStart = quayString(Res.string.card_play_from_start)
    val openDetails = quayString(Res.string.card_open_details)
    val watchlist = quayString(
        if (preference.watchlisted) Res.string.card_remove_from_watchlist else Res.string.card_add_to_watchlist,
    )
    val watched = quayString(if (preference.watched) Res.string.card_mark_unwatched else Res.string.card_mark_watched)
    return buildList {
        if (playable) {
            add(CardAction(play, Icons.Rounded.PlayArrow) { actions.play(ref, name, fromStart = false) })
            if (inProgress) add(CardAction(playFromStart, Icons.Rounded.Replay) { actions.play(ref, name, true) })
        }
        add(CardAction(openDetails, Icons.Rounded.Info, startsGroup = playable) { actions.open(ref) })
        if (!actions.preferencesLoaded) return@buildList
        add(
            CardAction(
                watchlist,
                if (preference.watchlisted) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                startsGroup = true,
            ) { actions.setWatchlisted(ref, !preference.watchlisted) },
        )
        add(
            CardAction(watched, if (preference.watched) Icons.Rounded.RemoveDone else Icons.Rounded.CheckCircle) {
                actions.setWatched(ref, !preference.watched)
            },
        )
    }
}

/** The menu of a card showing a catalog suggestion, headed by its poster or backdrop. */
@Composable
internal fun catalogCardMenu(item: CatalogItemDTO, poster: Boolean): CardMenuContent {
    val artwork = if (poster) {
        tmdbArtworkUrl(item.poster, "w342") ?: tmdbArtworkUrl(item.backdrop, "w500")
    } else {
        tmdbArtworkUrl(item.backdrop, "w780") ?: tmdbArtworkUrl(item.poster, "w500")
    }
    return CardMenuContent(
        header = CardMenuHeader(item.name, item.year?.toString(), artwork, if (poster) 2f / 3f else 16f / 9f),
        actions = titleCardActions(TitleRef.Catalog(item), item.name, playable = false, inProgress = false),
    )
}

/** The menu of a card showing a library title; it plays when the title has a video. */
@Composable
internal fun libraryCardMenu(title: TitleSummary, language: String): CardMenuContent {
    val name = title.name.resolve(language, fallback = title.originalTitle)
    return CardMenuContent(
        header = CardMenuHeader(name, title.year?.toString(), titleArtworkUrl(title)),
        actions = titleCardActions(
            ref = TitleRef.Library(title.id.value),
            name = name,
            playable = title.availableCount > 0,
            inProgress = false,
        ),
    )
}
