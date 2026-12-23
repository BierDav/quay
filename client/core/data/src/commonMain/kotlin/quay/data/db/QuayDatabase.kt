package quay.data.db

import androidx.room3.ColumnInfo
import androidx.room3.ColumnTypeConverters
import androidx.room3.ConstructedBy
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.Fts5
import androidx.room3.FtsOptions
import androidx.room3.RoomDatabase
import androidx.room3.RoomDatabaseConstructor
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.async.executeSQL
import quay.data.model.ShowEpisode
import quay.data.model.TitleSummary

/**
 * The version of the Room tables. Raise it with every change to an entity, a view or an index: Room then creates its
 * tables anew, and [follow] fills them from PowerSync's rows. Never 1, which is what PowerSync alone leaves behind.
 */
internal const val QUAY_DATABASE_VERSION = 2

/**
 * Finds a title by any word of its names, whatever its accents. It keeps where each word stands (`detail=full`, the
 * default): what someone types as one word can be several to SQLite, which is an error without that.
 */
@Fts5(
    contentEntity = TitleEntity::class,
    tokenizer = FtsOptions.TOKENIZER_UNICODE61,
    tokenizerArgs = ["remove_diacritics", "2"],
)
@Entity(tableName = "quay_titles_search")
data class TitleSearchEntity(@ColumnInfo(name = "search_text") val searchText: String)

/**
 * What the apps read, as Room sees it: tables that follow PowerSync's rows in the same file (see [LocalTable]).
 *
 * The DAOs only read. A write to these tables would reach neither the server nor PowerSync's own rows.
 */
@Database(
    version = QUAY_DATABASE_VERSION,
    entities = [
        EpisodeEntity::class,
        ImagePlaceholderEntity::class,
        MarkerEntity::class,
        ProfileEntity::class,
        ProfileImagePlaceholderEntity::class,
        SeasonEntity::class,
        TitleEntity::class,
        TitlePreferenceEntity::class,
        TitleSearchEntity::class,
        VideoEntity::class,
        WatchProgress::class,
    ],
    views = [ShowEpisode::class, TitleSummary::class],
)
@ColumnTypeConverters(Converters::class)
@ConstructedBy(QuayDatabaseConstructor::class)
abstract class QuayDatabase : RoomDatabase() {
    abstract fun titles(): TitleDao
    abstract fun progress(): ProgressDao
    abstract fun preferences(): PreferenceDao
    abstract fun markers(): MarkerDao
    abstract fun profiles(): ProfileDao
    abstract fun artwork(): ArtworkDao
}

/** Room generates what opens the database on each platform. */
@Suppress("KotlinNoActualForExpect")
internal expect object QuayDatabaseConstructor : RoomDatabaseConstructor<QuayDatabase> {
    override fun initialize(): QuayDatabase
}

/**
 * Creates the Room tables anew whenever their version changed, up or down: [follow] fills them again. Only Room's own
 * tables, never `dropAllTables`, which would take PowerSync's rows and the queued writes with them.
 */
internal fun RoomDatabase.Builder<QuayDatabase>.recreatingTables(): RoomDatabase.Builder<QuayDatabase> =
    fallbackToDestructiveMigration(dropAllTables = false)
        .addCallback(
            object : RoomDatabase.Callback() {
                override suspend fun onDestructiveMigration(connection: SQLiteConnection) {
                    // Another version's triggers may name columns the new tables don't have, and fail every sync.
                    val triggers = connection.prepare(SELECT_TRIGGERS).use { statement ->
                        buildList { while (statement.step()) add(statement.getText(0)) }
                    }
                    triggers.forEach { connection.executeSQL("DROP TRIGGER $it") }
                }
            },
        )
