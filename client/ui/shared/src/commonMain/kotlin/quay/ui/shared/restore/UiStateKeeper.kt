package quay.ui.shared.restore

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.navigation3.runtime.NavKey
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.IoDispatcher
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.navigation.QuayRoute
import kotlin.time.Clock

/**
 * Where a device keeps each profile's saved UI between launches, such as SharedPreferences, a file or
 * `localStorage`. Both calls may throw; the keeper treats a failed read as nothing saved and a failed write as
 * nothing lost but that write.
 */
interface UiStateStorage {
    /** What was last written for [profileId], or null. */
    fun read(profileId: String): String?

    fun write(profileId: String, value: String)
}

/** The player [UiStateKeeper] found open from the last run, and whether it plays on at once. */
class RestoredPlayback(val player: SavedPlayer, val autoplay: Boolean) {
    /** Opens [player]'s video where it stood, playing only with [autoplay]. */
    val request: PlaybackRequest
        get() = PlaybackRequest(
            titleId = player.titleId,
            episodeId = player.episodeId,
            videoId = player.videoId,
            title = player.title,
            subtitle = player.subtitle,
            startPositionSeconds = player.positionMs / 1_000.0,
            startPaused = !autoplay,
        )
}

/**
 * Keeps where one profile's app stands (its pages, how far each is scrolled, the season or search on it, and the
 * player) in [storage], so the app comes back there after a restart. The app saves on every navigation, once a
 * scroll settles, every few seconds while a video plays, and on the way down ([saveAndFreeze]).
 *
 * Reading never fails: whatever [storage] holds that can't be read, or that another version wrote, counts as
 * nothing saved, and the app starts on Home.
 */
@Stable
class UiStateKeeper(
    private val storage: UiStateStorage,
    val profileId: String,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    /** What the last run saved, read once; null when it saved nothing readable. */
    val restored: SavedUi? = readSaved()

    private var routes by mutableStateOf(restored?.pages?.map { it.route }.orEmpty())
    private var pages by mutableStateOf(restored?.pages.orEmpty().associate { pageKey(it.route) to PageMemory(it) })

    /**
     * The player as it stands. The last run's stays saved, though no longer playing, until it opens again or turns
     * out to be gone, so a restart before it opened doesn't forget it.
     */
    private var player by mutableStateOf(restored?.player?.copy(playing = false))
    private var playerTaken = false
    private var lastSavedAtMs = Long.MIN_VALUE

    /** Set on the way down, so closing the player or the profile as the app quits doesn't overwrite what it saved. */
    private var frozen = false

    /** The pages to open with: the last run's, bottom first, or Home. */
    val initialStack: List<QuayRoute>
        get() = routes.takeIf { it.isNotEmpty() } ?: listOf(QuayRoute.Home)

    /** The memory of [route]'s page, created the first time it is asked for. */
    fun page(route: QuayRoute): PageMemory {
        val key = pageKey(route)
        Snapshot.withoutReadObservation { pages[key] }?.let { return it }
        val created = PageMemory(null)
        Snapshot.withoutReadObservation { pages = pages + (key to created) }
        return created
    }

    /** The pages now open, bottom first; saved at once. A page that left the stack forgets its scroll. */
    fun setStack(stack: List<NavKey>) {
        val now = stack.filterIsInstance<QuayRoute>()
        if (now == routes) return
        routes = now
        val keys = now.mapTo(mutableSetOf(), ::pageKey)
        pages = pages.filterKeys { it in keys }
        save()
    }

    /**
     * The player as it stands now, or null once it closed. Opening, closing, playing and pausing save at once;
     * playing on, it saves every [PLAYER_SAVE_INTERVAL_MS].
     */
    fun updatePlayer(now: SavedPlayer?) {
        val before = player
        player = now
        val changed = before?.videoId != now?.videoId || before?.playing != now?.playing
        if (changed || clock() - lastSavedAtMs >= PLAYER_SAVE_INTERVAL_MS) save()
    }

    /** The player of [videoId] closed; a player that has since opened another video stays. */
    fun playerClosed(videoId: String) {
        if (player?.videoId == videoId) updatePlayer(null)
    }

    /**
     * The player the last run had open, once per keeper, with whether it plays at once: only when it was playing
     * and the app quit at most [AUTOPLAY_WINDOW_MS] ago.
     */
    fun takeRestoredPlayback(): RestoredPlayback? {
        if (playerTaken) return null
        playerTaken = true
        val saved = restored ?: return null
        val restoredPlayer = saved.player ?: return null
        return RestoredPlayback(restoredPlayer, saved.resumesPlaying(clock()))
    }

    /** Writes where the app stands now. */
    fun save() {
        if (!frozen) write()
    }

    /** Saves one last time as the app goes down, and keeps that until [thaw]. */
    fun saveAndFreeze() {
        if (frozen) return
        write()
        frozen = true
    }

    /** The app didn't go down after all (closing the window was called off): it saves again. */
    fun thaw() {
        frozen = false
    }

    /** What [save] writes, as of [nowMs]. */
    internal fun snapshot(nowMs: Long): SavedUi = SavedUi(
        version = SAVED_UI_VERSION,
        savedAtMs = nowMs,
        pages = savedPages(),
        player = player,
    )

    /** The pages as they would be saved; read in a snapshotFlow, it hears every scroll, season and search. */
    internal fun savedPages(): List<SavedPage> = routes.map { route -> pages[pageKey(route)].toSaved(route) }

    @Suppress("TooGenericExceptionCaught") // A failed write loses that write, never the app.
    private fun write() {
        val now = clock()
        try {
            storage.write(profileId, SavedUiCodec.encode(snapshot(now)))
            lastSavedAtMs = now
        } catch (_: Exception) {
            // The next save tries again.
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever storage holds, the app starts.
    private fun readSaved(): SavedUi? = try {
        SavedUiCodec.decode(storage.read(profileId))
    } catch (_: Exception) {
        null
    }

    internal companion object {
        /** How often the position of a video that plays on is saved. */
        const val PLAYER_SAVE_INTERVAL_MS = 5_000L

        /** How long a scroll, season or search has to stay put before it is saved. */
        const val PAGE_SAVE_DELAY_MS = 500L

        fun pageKey(route: QuayRoute): String = route.toString()
    }
}

/**
 * What one page remembers across launches: how far it is scrolled, and the season or search picked on it. Screens
 * read it through [LocalPageMemory] ([rememberPageListState] and its siblings).
 */
@Stable
class PageMemory internal constructor(saved: SavedPage?) {
    internal var scrollIndex by mutableIntStateOf(saved?.scrollIndex ?: 0)
    internal var scrollOffset by mutableIntStateOf(saved?.scrollOffset ?: 0)
    var season by mutableStateOf(saved?.season)
    var query by mutableStateOf(saved?.query)

    /** Where the last run left the page, until the page has scrolled back there or the user scrolled it. */
    internal var pendingScroll: Pair<Int, Int>? =
        saved?.takeIf { it.scrollIndex > 0 || it.scrollOffset > 0 }?.let { it.scrollIndex to it.scrollOffset }
}

private fun PageMemory?.toSaved(route: QuayRoute): SavedPage = SavedPage(
    route = route,
    scrollIndex = this?.scrollIndex ?: 0,
    scrollOffset = this?.scrollOffset ?: 0,
    season = this?.season,
    query = this?.query?.takeIf { it.isNotEmpty() },
)

/** Keeps [keeper] up to date with [backStack] and its pages: the stack at once, the pages once they settle. */
@OptIn(FlowPreview::class)
@Composable
internal fun KeepUiState(keeper: UiStateKeeper, backStack: List<NavKey>) {
    LaunchedEffect(keeper, backStack) {
        launch { snapshotFlow { backStack.toList() }.collect(keeper::setStack) }
        snapshotFlow { keeper.savedPages() }
            .drop(1)
            .debounce(UiStateKeeper.PAGE_SAVE_DELAY_MS)
            .collect { keeper.save() }
    }
}

/**
 * The player the last run had open, if its video is still here; otherwise null, and it is forgotten. Opens it
 * paused unless [RestoredPlayback.autoplay].
 */
suspend fun UiStateKeeper.restorePlayback(store: ProfileSyncStore): PlaybackRequest? {
    val restored = takeRestoredPlayback() ?: return null
    val videoId = restored.player.videoId
    if (!videoExists(store, videoId)) {
        playerClosed(videoId)
        return null
    }
    return restored.request
}

/** Removes the title pages in [stack] whose titles are gone from the library, such as ones deleted meanwhile. */
internal suspend fun dropMissingTitles(store: ProfileSyncStore, stack: MutableList<NavKey>) {
    val missing = missingTitles(store, stack.filterIsInstance<QuayRoute.TitleDetail>().map { it.titleId })
    if (missing.isEmpty()) return
    stack.removeAll { it is QuayRoute.TitleDetail && it.titleId in missing }
    if (stack.isEmpty()) stack.add(QuayRoute.Home)
}

/** Which of [titleIds] are no longer in [store]'s library, such as titles deleted since the last run. */
suspend fun missingTitles(store: ProfileSyncStore, titleIds: Collection<String>): Set<String> =
    titleIds.distinct().filterNot { titleExists(store, it) }.toSet()

@Suppress("TooGenericExceptionCaught") // A database that can't answer keeps the page; it shows its own error.
private suspend fun titleExists(store: ProfileSyncStore, titleId: String): Boolean = try {
    withContext(IoDispatcher) {
        store.session.database.titlesQueries.selectById(titleId).awaitAsOneOrNull() != null
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    true
}

@Suppress("TooGenericExceptionCaught") // A database that can't answer can't vouch for the video either.
private suspend fun videoExists(store: ProfileSyncStore, videoId: String): Boolean = try {
    withContext(IoDispatcher) {
        store.session.database.titlesQueries.selectVideoById(videoId).awaitAsOneOrNull() != null
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
