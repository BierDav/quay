@file:OptIn(ExperimentalAtomicApi::class)

package quay.ui.shared.restore

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.navigation3.runtime.NavKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import quay.data.model.TitleId
import quay.data.model.VideoId
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.ForwardHistory
import quay.ui.shared.IoDispatcher
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.navigation.QuayRoute
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Clock

/**
 * Where a device keeps each profile's saved UI between launches, such as SharedPreferences, a file or
 * `localStorage`. Both calls may throw; the keeper treats a failed read as nothing saved and a failed write as
 * nothing lost but that write.
 */
interface UiStateStorage {
    /** What was last written under [key], or null. */
    fun read(key: String): String?

    /**
     * Stores [value] under [key], unless a write with a higher [sequence] already landed there: writes from the
     * main thread and from a shutdown hook can overlap, and the later one has to stay. The write is all or nothing.
     */
    fun write(key: String, value: String, sequence: Long)
}

/**
 * The key one profile's UI is kept under: its server and its ID, so a profile of another server, or another
 * profile, never opens on this one's pages.
 */
fun uiStateKey(server: String, profileId: String): String = "${server.trimEnd('/')}|$profileId"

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

/** Orders every write of this process, whichever keeper or thread makes it; see [UiStateStorage.write]. */
private val writeSequence = AtomicLong(0L)

/**
 * Keeps where one profile's app stands (its pages, how far each is scrolled, the season or search on it, and the
 * player) in [storage] under [key] ([uiStateKey]), so the app comes back there after a restart. The app saves on
 * every navigation, once a scroll settles, every few seconds while a video plays, and on the way down
 * ([saveAndFreeze]), which is also when it notes the time it went down.
 *
 * Reading never fails: whatever [storage] holds that can't be read, or that another version wrote, counts as
 * nothing saved, and the app starts on Home.
 */
@Stable
class UiStateKeeper(
    private val storage: UiStateStorage,
    val key: String,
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
    private val playerTaken = AtomicBoolean(false)

    /** When the last write landed; null before the first, so the first update of the player always saves. */
    @Volatile
    private var lastSavedAtMs: Long? = null

    /** Set on the way down, so closing the player or the profile as the app quits doesn't overwrite what it saved. */
    private val frozen = AtomicBoolean(false)

    /** What the app saved as it went down, which later calls to [saveAndFreeze] write again with a later exit. */
    @Volatile
    private var frozenUi: SavedUi? = null

    /**
     * The pages to open with: the last run's, bottom first, or Home. A page saved twice in a row, as an earlier
     * version could save it, opens once: the stack can't show the same page twice under one key. Who is watching is
     * where one leaves a profile for another, so a profile left there opens on Home, not on asking again.
     */
    val initialStack: List<QuayRoute>
        get() {
            val stack = routes.filter { it != QuayRoute.Settings }
                .map { if (it == QuayRoute.Account) QuayRoute.Home else it }
            return stack.filterIndexed { index, route -> index == 0 || stack[index - 1] != route }
                .ifEmpty { listOf(QuayRoute.Home) }
        }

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
        val last = lastSavedAtMs
        if (changed || last == null || clock() - last >= PLAYER_SAVE_INTERVAL_MS) save()
    }

    /** The player of [videoId] closed; a player that has since opened another video stays. */
    fun playerClosed(videoId: String) {
        if (player?.videoId == videoId) updatePlayer(null)
    }

    /**
     * The player the last run had open, once per keeper (and a keeper lives as long as the process), with whether
     * it plays at once: only when it was playing and the app went down at most [AUTOPLAY_WINDOW_MS] ago. Claiming
     * it clears the last run's exit on disk, so a crash while it opens doesn't play on again.
     */
    fun takeRestoredPlayback(): RestoredPlayback? {
        if (!playerTaken.compareAndSet(expectedValue = false, newValue = true)) return null
        val saved = restored ?: return null
        if (saved.exitedAtMs != null) save()
        val restoredPlayer = saved.player ?: return null
        return RestoredPlayback(restoredPlayer, saved.resumesPlaying(clock()))
    }

    /** Writes where the app stands now, as it runs: no exit is noted, so a crash after it reopens paused. */
    fun save() {
        // Numbered before the check, so a freeze that comes between numbers its write after this one.
        val sequence = writeSequence.incrementAndFetch()
        if (frozen.load()) return
        write(snapshot(clock()), sequence)
    }

    /**
     * Writes where the app stands now and notes that it went down now, without freezing: for a page the browser may
     * discard once hidden, but that may also come back and carry on.
     */
    fun saveExit() {
        val sequence = writeSequence.incrementAndFetch()
        if (frozen.load()) return
        val now = clock()
        write(snapshot(now).copy(exitedAtMs = now), sequence)
    }

    /**
     * Saves one last time as the app goes down, with the time it went down, and keeps that until [thaw]. Called
     * again (the Mac's window closed first, its process ends later), it writes the same state with the later exit.
     * Safe from any thread; it waits for nothing but [storage].
     */
    fun saveAndFreeze() {
        frozen.store(true)
        val sequence = writeSequence.incrementAndFetch()
        val now = clock()
        val ui = frozenUi ?: snapshot(now).also { frozenUi = it }
        write(ui.copy(exitedAtMs = now), sequence)
    }

    /**
     * The app didn't go down after all (the quit was called off, Android brought it back, or the page shows again):
     * it saves again, at once, so the exit it noted no longer stands should it crash from here.
     */
    fun thaw() {
        frozenUi = null
        frozen.store(false)
        save()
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
    private fun write(ui: SavedUi, sequence: Long) {
        try {
            storage.write(key, SavedUiCodec.encode(ui), sequence)
            lastSavedAtMs = ui.savedAtMs
        } catch (_: Exception) {
            // The next save tries again.
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever storage holds, the app starts.
    private fun readSaved(): SavedUi? = try {
        SavedUiCodec.decode(storage.read(key))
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
 * What one page remembers across launches: how far it is scrolled, the season or search picked on it, and on a TV
 * the item that had focus. Screens read it through [LocalPageMemory] ([rememberPageListState] and its siblings).
 */
@Stable
class PageMemory internal constructor(saved: SavedPage?) {
    internal var scrollIndex by mutableIntStateOf(saved?.scrollIndex ?: 0)
    internal var scrollOffset by mutableIntStateOf(saved?.scrollOffset ?: 0)
    internal var scrollKey by mutableStateOf(saved?.scrollKey)
    var season by mutableStateOf(saved?.season)
    var query by mutableStateOf(saved?.query)

    /** The key of the item that last had focus on a TV page, which takes focus again when the page comes back. */
    var focus by mutableStateOf(saved?.focus)

    /** Where the last run left the page, until the page has scrolled back there or the user scrolled it. */
    internal var pendingScroll by mutableStateOf(
        saved?.takeIf { it.scrollIndex > 0 || it.scrollOffset > 0 }
            ?.let { ScrollPosition(it.scrollIndex, it.scrollOffset, it.scrollKey) },
    )

    /** Whether the page is still on its way back to where the last run left it. */
    val scrollingBack: Boolean get() = pendingScroll != null
}

private fun PageMemory?.toSaved(route: QuayRoute): SavedPage = SavedPage(
    route = route,
    scrollIndex = this?.scrollIndex ?: 0,
    scrollOffset = this?.scrollOffset ?: 0,
    scrollKey = this?.scrollKey,
    focus = this?.focus,
    season = this?.season,
    query = this?.query?.takeIf { it.isNotEmpty() },
)

/** Gives [route]'s page its memory in [keeper], so it scrolls back to where it was and remembers its choices. */
@Composable
fun PageMemoryOf(keeper: UiStateKeeper?, route: QuayRoute, content: @Composable () -> Unit) {
    if (keeper == null) {
        content()
        return
    }
    val memory = remember(keeper, route) { keeper.page(route) }
    CompositionLocalProvider(LocalPageMemory provides memory, content = content)
}

/** Keeps [keeper] up to date with [backStack] and its pages: the stack at once, the pages once they settle. */
@Composable
internal fun KeepUiState(keeper: UiStateKeeper, backStack: List<NavKey>) {
    LaunchedEffect(keeper, backStack) {
        snapshotFlow { backStack.toList() }.collect(keeper::setStack)
    }
    KeepPagesSaved(keeper)
}

/** Saves [keeper] once its pages' scroll, season, search or focus stayed put for [UiStateKeeper.PAGE_SAVE_DELAY_MS]. */
@OptIn(FlowPreview::class)
@Composable
fun KeepPagesSaved(keeper: UiStateKeeper) {
    LaunchedEffect(keeper) {
        snapshotFlow { keeper.savedPages() }
            .drop(1)
            .debounce(UiStateKeeper.PAGE_SAVE_DELAY_MS)
            .collect { keeper.save() }
    }
}

/**
 * The player the last run had open, if its video is still here; otherwise null, and it is forgotten. Opens it
 * paused unless [RestoredPlayback.autoplay]. With [platform], the server is asked too, as the library on the device
 * may not have caught up yet with a video deleted while the app was closed.
 */
suspend fun UiStateKeeper.restorePlayback(
    store: ProfileSyncStore,
    platform: QuayPlatformBridge? = null,
): RestoredPlayback? = restorePlayback(
    existsHere = { videoExists(store, it) },
    goneOnServer = { videoId -> platform != null && videoGoneOnServer(platform, videoId) },
)

/** [restorePlayback] with the checks given: the library on the device, then the server. */
internal suspend fun UiStateKeeper.restorePlayback(
    existsHere: suspend (videoId: String) -> Boolean,
    goneOnServer: suspend (videoId: String) -> Boolean,
): RestoredPlayback? {
    val restored = takeRestoredPlayback() ?: return null
    val videoId = restored.player.videoId
    if (!existsHere(videoId) || goneOnServer(videoId)) {
        playerClosed(videoId)
        return null
    }
    return restored
}

/** How long the app waits for the server to vouch for a restored video before opening it anyway. */
private const val SERVER_CHECK_TIMEOUT_MS = 5_000L

/** Whether the server's [status] for a video says for sure it is gone or no longer this profile's. */
internal fun isGoneStatus(status: Int): Boolean = status == 403 || status == 404 || status == 410

@Suppress("TooGenericExceptionCaught") // Only a clear answer drops it: offline, or a slow server, it opens.
private suspend fun videoGoneOnServer(platform: QuayPlatformBridge, videoId: String): Boolean = try {
    val status = withTimeoutOrNull(SERVER_CHECK_TIMEOUT_MS) {
        platform.withApi { it.videos.getVideo(videoId).status }
    }
    status != null && isGoneStatus(status)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}

/**
 * Removes the title pages in [stack] whose titles are gone from the library, such as ones deleted meanwhile, first
 * as the app opens and again once the library has caught up with the server. Only [restored] titles are looked at:
 * those the last run left open. Pages removed this way don't count as gone back from ([history]).
 */
suspend fun dropMissingTitles(
    store: ProfileSyncStore,
    stack: MutableList<NavKey>,
    restored: Collection<String>,
    history: ForwardHistory? = null,
) {
    if (restored.isEmpty()) return
    removeTitles(stack, missingTitles(store, restored), history)
    awaitLibrarySynced(store)
    removeTitles(stack, missingTitles(store, restored), history)
}

/** Removes the pages of [missing] titles from [stack], leaving Home if nothing else is left. */
internal fun removeTitles(stack: MutableList<NavKey>, missing: Set<String>, history: ForwardHistory? = null) {
    if (missing.isEmpty()) return
    val gone = stack.filter { it is QuayRoute.TitleDetail && it.titleId in missing }
    if (gone.isEmpty()) return
    history?.forget(gone)
    stack.removeAll(gone.toSet())
    if (stack.isEmpty()) stack.add(QuayRoute.Home)
}

/** Waits until the library on the device has caught up with the server since this call, however long it takes. */
private suspend fun awaitLibrarySynced(store: ProfileSyncStore) {
    val status = store.powerSync.currentStatus
    val before = status.lastSyncedAt
    status.asFlow().first { it.lastSyncedAt != null && it.lastSyncedAt != before && !it.downloading }
}

/** Which of [titleIds] are no longer in [store]'s library, such as titles deleted since the last run. */
suspend fun missingTitles(store: ProfileSyncStore, titleIds: Collection<String>): Set<String> =
    titleIds.distinct().filterNot { titleExists(store, it) }.toSet()

@Suppress("TooGenericExceptionCaught") // A database that can't answer keeps the page; it shows its own error.
private suspend fun titleExists(store: ProfileSyncStore, titleId: String): Boolean = try {
    store.session.database.read { titles().has(TitleId(titleId)) }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    true
}

@Suppress("TooGenericExceptionCaught") // A database that can't answer can't vouch for the video either.
private suspend fun videoExists(store: ProfileSyncStore, videoId: String): Boolean = try {
    store.session.database.read { titles().video(VideoId(videoId)) } != null
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
