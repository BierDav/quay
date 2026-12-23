package quay.data.db

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import com.powersync.PowerSyncDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import quay.data.model.EpisodeId
import quay.data.model.FoundTitle
import quay.data.model.ProfileId
import quay.data.model.TitleId
import quay.data.model.TitleSummary
import kotlin.concurrent.Volatile
import kotlin.time.Instant

/**
 * Pages of titles. The widest window shows about 60 cards at once, and a page is loaded a screenful before it is
 * scrolled to. The list has its full length from the start, so a jump far down it loads only what is shown there.
 *
 * Without a maxSize: with one, Paging 3.5.1 to at least 3.5.3 ends the app when rows are loaded again just after it
 * dropped the page a list asked for last. So a list keeps what it passed, until a sync or a jump loads it again.
 */
private val PAGES = PagingConfig(
    pageSize = 60,
    prefetchDistance = 60,
    initialLoadSize = 120,
    jumpThreshold = 240,
)

/**
 * Writes a slot's row in one statement, reading the fields it keeps from the row as it is when it writes, so a
 * duration synced in from another device can't be overwritten by an older copy read moments before.
 *
 * It writes to PowerSync's view, whose triggers queue the whole row for upload and pass it on to Room's table.
 */
private const val SAVE_PROGRESS = """
    INSERT OR REPLACE INTO progress (
        id, profile_id, title_id, episode_id, position_seconds, duration_seconds, duration_updated_at, watched,
        created_at, updated_at
    )
    SELECT
        ?1, ?2, ?3, ?4, ?5,
        coalesce(?6, existing.duration_seconds),
        CASE
            WHEN ?6 IS NOT NULL THEN ?8
            WHEN existing.duration_seconds IS NOT NULL THEN coalesce(existing.duration_updated_at, existing.updated_at)
        END,
        ?7,
        coalesce(existing.created_at, ?8),
        ?8
    FROM (SELECT 1) AS slot
    LEFT JOIN progress AS existing ON existing.id = ?1"""

/**
 * A profile's database as the app uses it: queries through [QuayDatabase]'s DAOs, and the one write there is.
 *
 * Signing out and adding a profile close it while its pages are still on screen. A query made after that is cancelled
 * rather than failed, which would end the app; a write still fails.
 */
class LocalDatabase internal constructor(private val room: QuayDatabase, private val powerSync: PowerSyncDatabase) {
    @Volatile private var closed = false

    /** Runs [query] once. */
    @Suppress("TooGenericExceptionCaught") // Platform drivers report a closed connection with different exceptions.
    suspend fun <T> read(query: suspend QuayDatabase.() -> T): T = try {
        room.query()
    } catch (failure: Exception) {
        throw cancellationIfClosed(failure)
    }

    /** What [query] finds, now and after every change to a table it reads. */
    fun <T> watch(query: QuayDatabase.() -> Flow<T>): Flow<T> =
        flow { emitAll(room.query()) }.catch { throw cancellationIfClosed(it) }

    /**
     * The library, the latest added first, loaded as it is scrolled and again after every change. For one list alone:
     * what is loaded lies around the place a list shows, so of two lists each would throw away what the other shows.
     */
    fun library(): Flow<PagingData<TitleSummary>> = pages({ titles().library() }) { titles().placeInLibrary(it.id) }

    /** The titles on [profileId]'s watchlist, as in [library]. */
    fun watchlist(profileId: ProfileId): Flow<PagingData<TitleSummary>> =
        pages({ titles().watchlist(profileId) }) { titles().placeInWatchlist(profileId, it.id) }

    /** What [query] finds, in pages; [placeOf] says how many rows come before one of them now. */
    private fun <T : Any> pages(
        query: QuayDatabase.() -> PagingSource<Int, T>,
        placeOf: suspend QuayDatabase.(T) -> Int?,
    ): Flow<PagingData<T>> = Pager(PAGES) { FollowingPagingSource(room.query()) { room.placeOf(it) } }.flow.onEach {
        // A Pager can emit a new generation without reading a single row from the closed database.
        if (closed) throw CancellationException("The profile's database is closed")
    }

    /**
     * The titles that have a word for each of [text]'s that begins like it, in their name in any language or their
     * original title, whatever the accents and capitals. The best match comes first.
     */
    suspend fun searchTitles(text: String, limit: Int): List<FoundTitle> {
        val words = wordsOf(text)
        return if (words.isEmpty()) {
            emptyList()
        } else {
            read {
                titles().search(words.joinToString(" ") { "\"$it\"*" }, limit)
            }
        }
    }

    /** Saves how far a film or episode was watched as the row [id], and queues that row for upload. */
    internal suspend fun saveProgress(
        id: String,
        profileId: ProfileId,
        titleId: TitleId,
        episodeId: EpisodeId?,
        positionSeconds: Double,
        durationSeconds: Double?,
        watched: Boolean,
        now: Instant,
    ) {
        val values = listOf(
            id,
            profileId.value,
            titleId.value,
            episodeId?.value,
            positionSeconds,
            durationSeconds,
            watched,
            now.toString(),
        )
        powerSync.execute(SAVE_PROGRESS, values)
    }

    /** Closes the database for good, once what runs on it is done. */
    internal suspend fun close() {
        closed = true
        powerSync.close()
    }

    private fun cancellationIfClosed(failure: Throwable): Throwable =
        if (closed) CancellationException("The profile's database is closed", failure) else failure
}

/**
 * What SQLite keeps in a word besides letters and digits: marks that belong to the letter before them, such as an
 * accent typed on its own or a Hindi vowel sign, and other numbers, as in "M³GAN".
 */
private val IN_WORDS = setOf(
    CharCategory.NON_SPACING_MARK,
    CharCategory.COMBINING_SPACING_MARK,
    CharCategory.ENCLOSING_MARK,
    CharCategory.LETTER_NUMBER,
    CharCategory.OTHER_NUMBER,
)

/**
 * The words in what someone typed to search for. A surrogate pair stays whole, whether it is a letter or an emoji:
 * SQLite splits each word again as it split the titles, and knows. Half a pair would only break the statement.
 */
private fun wordsOf(text: String): List<String> = text.mapIndexed { index, char ->
    val paired = when {
        char.isHighSurrogate() -> text.getOrNull(index + 1)?.isLowSurrogate() == true
        char.isLowSurrogate() -> text.getOrNull(index - 1)?.isHighSurrogate() == true
        else -> false
    }
    if (paired || char.isLetterOrDigit() || char.category in IN_WORDS) char else ' '
}.joinToString("").split(' ').filter { it.isNotEmpty() }
