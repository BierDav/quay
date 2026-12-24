package quay.data.sync

import androidx.room3.useReaderConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.powersync.DatabaseDriverFactory
import com.powersync.PersistentConnectionFactory
import kotlinx.coroutines.flow.first
import quay.data.TEST_PROFILE
import quay.data.model.TitleId
import quay.data.withNewStore
import quay.data.withStore
import quay.data.withTempDir
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Instant

/** What the web app reads from Room, on statements that cut whole numbers to 32 bits as PowerSync's web driver does. */
class ExactLongsTest {
    @Test
    fun `whole numbers of any size are read as they are`() = withNewStore { store ->
        val edge = Int.MAX_VALUE.toLong()
        val exact = 1L shl 53
        val numbers = listOf(0L, 1L, -1L, edge, edge + 1, -edge - 1, -edge - 2, 1_798_056_000_000, -1_798_056_000_000) +
            listOf(1L shl 32, -(1L shl 32), exact, -exact, Long.MAX_VALUE, Long.MIN_VALUE)
        // Largest first, each beside itself under the same name, as in a join.
        val query = "SELECT value AS n, value AS n FROM json_each(?) ORDER BY value DESC LIMIT ? OFFSET 0"
        val read = store.session.database.read {
            useReaderConnection { reader ->
                reader.usePrepared(withExactLongs(query, columns = 2)) { row ->
                    row.bindText(1, numbers.toString())
                    row.bindLong(2, 100)
                    val cut = CutStatement(row)
                    buildList { while (cut.step()) add(cut.getExactLong(0) to cut.getExactLong(1)) }
                }
            }
        }
        assertEquals(numbers.sortedDescending().map { it to it }, read)
    }

    @Test
    fun `everything else is read as before`() = withNewStore { store ->
        val query = "SELECT NULL, 30.0, 2.5e12, '5000000000', x'0102'"
        store.session.database.read {
            useReaderConnection { reader ->
                reader.usePrepared(withExactLongs(query, columns = 5)) { row ->
                    row.step()
                    assertEquals(true, row.isNull(0))
                    assertEquals(listOf(30.0, 2.5e12), listOf(row.getDouble(1), row.getDouble(2)))
                    assertEquals("5000000000", row.getText(3))
                    assertContentEquals(byteArrayOf(1, 2), row.getBlob(4))
                }
            }
        }
    }

    @Test
    fun `the times and sizes the screens show are not cut`() = withTempDir { dir ->
        withStore(dir, connections = CuttingConnections()) { store ->
            // In milliseconds and 32 bits, the later of the two times is the smaller one.
            val times = listOf("2026-12-20T20:00:00.250Z", "2026-12-10T20:00:00.500Z").map(Instant::parse)
            for ((index, time) in times.withIndex()) {
                store.powerSync.execute(
                    "INSERT INTO progress (id, profile_id, title_id, position_seconds, watched, created_at, " +
                        "updated_at) VALUES (?, ?, 'film', 60.5, 0, ?, ?)",
                    listOf("p-$index", TEST_PROFILE.value, time.toString(), time.toString()),
                )
            }
            store.powerSync.execute(
                "INSERT INTO videos (id, title_id, state, size_bytes) VALUES ('v', 'film', 'ready', 21500000000)",
            )

            val database = store.session.database
            assertEquals(times, database.watch { progress().ofProfile(TEST_PROFILE) }.first().map { it.updatedAt })
            val stored = database.watch { titles().storedVideos(TitleId("film")) }.first()
            assertEquals(listOf(21_500_000_000), stored.map { it.uploadedBytes })
        }
    }

    private class CutStatement(private val row: SQLiteStatement) : SQLiteStatement by row {
        override fun getLong(index: Int): Long = row.getLong(index).toInt().toLong()
    }

    /** Runs the queries of Room's tables as [WorkerConnection] does, on a driver that cuts whole numbers. */
    private class CuttingConnections : PersistentConnectionFactory {
        private val real = DatabaseDriverFactory()

        override fun resolveDefaultDatabasePath(dbFilename: String) = real.resolveDefaultDatabasePath(dbFilename)

        override fun openInMemoryConnection() = real.openInMemoryConnection()

        override fun openConnection(path: String, openFlags: Int): SQLiteConnection {
            val connection = real.openConnection(path, openFlags)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    if (!sql.startsWith("SELECT") || "quay_" !in sql) return connection.prepare(sql)
                    val plain = connection.prepare(sql)
                    val columns = plain.getColumnCount()
                    val names = List(columns, plain::getColumnName)
                    plain.close()
                    val cut = CutStatement(connection.prepare(withExactLongs(sql, columns)))
                    return object : SQLiteStatement by cut {
                        override fun getLong(index: Int): Long = cut.getExactLong(index)

                        override fun getColumnName(index: Int): String = names[index]
                    }
                }
            }
        }
    }
}
