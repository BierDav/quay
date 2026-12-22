import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.async.coroutines.awaitCreate
import app.cash.sqldelight.async.coroutines.awaitQuery
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneNotNull
import app.cash.sqldelight.coroutines.mapToOneOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import quay.data.db.QuayDatabase
import quay.data.db.createQuayDatabase
import quay.data.model.LocalizedText
import quay.data.model.TitleKind
import quay.sqlite.SqliteDatabase
import quay.sqlite.SqliteDriver
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val NOW = Instant.parse("2026-12-22T10:00:00Z")

private suspend fun withDatabase(dir: String, body: suspend (QuayDatabase, SqliteDriver) -> Unit) {
    val sqlite = SqliteDatabase("$dir/quay.db")
    val driver = SqliteDriver(sqlite)
    try {
        QuayDatabase.Schema.awaitCreate(driver)
        body(createQuayDatabase(driver), driver)
    } finally {
        driver.close()
        sqlite.close()
    }
}

private suspend fun QuayDatabase.save(id: String, position: Double = 1.0, profile: String = "p", duration: Double? = null) =
    progressQueries.saveSlot(
        id = id,
        profileId = profile,
        titleId = "t-$id",
        episodeId = null,
        positionSeconds = position,
        durationSeconds = duration,
        now = NOW,
        watched = false,
    )

private suspend fun QuayDatabase.ids(): List<String> =
    progressQueries.selectByProfile("p").awaitAsList().map { it.id }.sorted()

internal suspend fun insertTitle(id: String, execute: suspend (String) -> Unit) = execute(
    """
    INSERT INTO titles(id, kind, tmdb_id, original_title, original_language, name, overview, tagline, genres, year,
        poster, logo, fetched_at, added_at, updated_at)
    VALUES ('$id', 'movie', 42, 'Grüße 🎬', 'de', '{"en":"Greetings","de":"Grüße"}', '{}', '{}', '[{"en":"Drama"}]', 2026,
        '{"en":"/p.jpg"}', '{}', '2026-12-13 04:00:00.123456+00', '2026-12-13T04:00:00Z', '2026-12-13T04:00:00Z')
    """.trimIndent(),
)

@Suppress("LongMethod") // One test after the other.
internal fun sqlDelightTests() {
    test("creates the schema and reads back typed rows", DotKtBugs.X64_TYPESPEC) { dir ->
        withDatabase(dir) { db, driver ->
            insertTitle("t1") { driver.await(null, it, 0) }
            val title = db.titlesQueries.selectById("t1").awaitAsOne()
            assertEquals(TitleKind.MOVIE, title.kind)
            assertEquals("Grüße 🎬", title.original_title)
            assertEquals(LocalizedText.serializer().descriptor.serialName.isNotEmpty(), true)
            assertEquals(1, title.genres.size)
            assertEquals(2026L, title.year)
            assertEquals(null, title.backdrop)
            assertEquals(null, db.titlesQueries.selectById("nope").awaitAsOneOrNull())
            assertEquals(1, db.titlesQueries.selectAllSummaries().awaitAsList().size)

            db.save("a", position = 305.5, duration = 2700.0)
            val row = db.progressQueries.selectForTitle("p", "t-a").awaitAsOne()
            assertEquals(305.5, row.position_seconds)
            assertEquals(2700.0, row.duration_seconds)
            assertEquals(false, row.watched)
            assertEquals(NOW, row.created_at)
        }
    }

    test("binds and reads every column type, and null", DotKtBugs.X64_TYPESPEC) { dir ->
        withDatabase(dir) { _, driver ->
            driver.await(null, "CREATE TABLE v(l INTEGER, d REAL, s TEXT, b BLOB, f INTEGER)", 0)
            val bytes = byteArrayOf(0, 1, -1, 127, -128)
            val changed = driver.await(null, "INSERT INTO v VALUES (?, ?, ?, ?, ?), (NULL, NULL, NULL, NULL, NULL)", 5) {
                bindLong(0, Long.MIN_VALUE)
                bindDouble(1, 0.1)
                bindString(2, "a'\u0000b")
                bindBytes(3, bytes)
                bindBoolean(4, true)
            }
            assertEquals(2L, changed, "changed rows")
            driver.awaitQuery(null, "SELECT * FROM v", { row ->
                assertEquals(true, row.next().await())
                assertEquals(Long.MIN_VALUE, row.getLong(0))
                assertEquals(0.1, row.getDouble(1))
                assertEquals(true, row.getString(2)?.startsWith("a'"))
                assertEquals(bytes.toList(), row.getBytes(3)?.toList())
                assertEquals(true, row.getBoolean(4))
                assertEquals(true, row.next().await())
                assertEquals(null, row.getLong(0))
                assertEquals(null, row.getDouble(1))
                assertEquals(null, row.getString(2))
                assertEquals(null, row.getBytes(3))
                assertEquals(null, row.getBoolean(4))
                assertEquals(false, row.next().await())
            }, 0)
        }
    }

    test("commits, rolls back and nests transactions", DotKtBugs.X64_TYPESPEC) { dir ->
        withDatabase(dir) { db, _ ->
            val hooks = mutableListOf<String>()
            db.transaction {
                afterCommit { hooks += "commit" }
                db.save("a")
                db.save("b")
            }
            assertEquals(listOf("a", "b"), db.ids())

            db.transaction {
                afterRollback { hooks += "rollback" }
                db.save("c")
                rollback()
            }
            assertEquals(listOf("a", "b"), db.ids(), "after rollback()")

            val failure = assertFails {
                db.transaction {
                    db.save("d")
                    error("boom")
                }
            }
            assertEquals("boom", failure.message)
            assertEquals(listOf("a", "b"), db.ids(), "after an exception")

            val result = db.transactionWithResult<Int> {
                db.save("e")
                db.transaction { db.save("f") }
                7
            }
            assertEquals(7, result)
            assertEquals(listOf("a", "b", "e", "f"), db.ids(), "after a nested commit")

            db.transaction {
                db.save("g")
                db.transaction {
                    db.save("h")
                    rollback()
                }
            }
            // SQLDelight rolls back the outer transaction when an inner one did.
            assertEquals(listOf("a", "b", "e", "f"), db.ids(), "after a nested rollback")
            assertEquals(listOf("commit", "rollback"), hooks)
        }
    }

    test("keeps other coroutines out of an open transaction", DotKtBugs.X64_TYPESPEC) { dir ->
        withDatabase(dir) { db, _ ->
            coroutineScope {
                val inside = CompletableDeferred<Unit>()
                val transaction = launch(Dispatchers.Default) {
                    db.transaction {
                        db.save("mine")
                        inside.complete(Unit)
                        delay(100.milliseconds)
                        rollback()
                    }
                }
                inside.await()
                db.save("theirs")
                transaction.join()
            }
            assertEquals(listOf("theirs"), db.ids())
        }
    }

    test("a cancelled transaction rolls back and frees the connection", DotKtBugs.X64_TYPESPEC) { dir ->
        withDatabase(dir) { db, _ ->
            coroutineScope {
                val inside = CompletableDeferred<Unit>()
                val transaction = launch(Dispatchers.Default) {
                    db.transaction {
                        db.save("a")
                        inside.complete(Unit)
                        delay(10_000.milliseconds)
                    }
                }
                inside.await()
                transaction.cancelAndJoin()
            }
            assertEquals(emptyList(), db.ids())
            db.save("b")
            assertEquals(listOf("b"), db.ids())
        }
    }

    test("a failing statement reports SQLite's message and leaves the connection usable", DotKtBugs.X64_TYPESPEC) { dir ->
        withDatabase(dir) { db, driver ->
            val failure = assertFails { driver.await(null, "INSERT INTO nowhere VALUES (1)", 0) }
            assertEquals(true, failure.message?.contains("no such table: nowhere"), "message ${failure.message}")
            val constraint = assertFails {
                driver.await(null, "INSERT INTO people(id, tmdb_id, name, fetched_at, updated_at) VALUES ('x', NULL, '', '', '')", 0)
            }
            assertEquals(true, constraint.message?.contains("NOT NULL constraint failed"), "message ${constraint.message}")
            db.save("a")
            assertEquals(listOf("a"), db.ids())
        }
    }

    test("Query.asFlow() gives a row that may be missing", DotKtBugs.X64_TYPESPEC) { dir ->
        withDatabase(dir) { db, driver ->
            val title = db.titlesQueries.selectById("t1").asFlow().mapToOneOrNull(Dispatchers.Default)
            assertEquals(null, title.first())
            insertTitle("t1") { driver.await(null, it, 0) }
            assertEquals("t1", title.first()?.id)
            assertEquals("t1", db.titlesQueries.selectById("t1").asFlow().mapToOneNotNull(Dispatchers.Default).first().id)
        }
    }
    test("Query.asFlow() emits again after a write, and only then", DotKtBugs.X64_TYPESPEC) { dir ->
        withDatabase(dir) { db, driver ->
            coroutineScope {
                val seen = Channel<List<String>>(Channel.UNLIMITED)
                val collector = launch(Dispatchers.Default) {
                    db.progressQueries.selectByProfile("p").asFlow().mapToList(Dispatchers.Default)
                        .collect { rows -> seen.send(rows.map { it.id }.sorted()) }
                }
                assertEquals(emptyList(), seen.receive())
                db.save("a")
                assertEquals(listOf("a"), seen.receive())

                // One emission for a whole transaction.
                db.transaction {
                    db.save("b")
                    yield()
                    db.save("c")
                }
                assertEquals(listOf("a", "b", "c"), seen.receive())

                db.transaction {
                    db.save("d")
                    rollback()
                }
                insertTitle("t1") { driver.await(null, it, 0) }
                assertEquals(null, withTimeoutOrNull(200.milliseconds) { seen.receive() }, "after a rollback")

                // Goes on emitting, once per write.
                repeat(10) { n ->
                    db.save("e$n")
                    assertEquals(n + 4, seen.receive().size, "rows after write $n")
                }
                collector.cancelAndJoin()

                db.save("e")
                assertEquals(null, withTimeoutOrNull(100.milliseconds) { seen.receive() }, "after the collector stopped")
            }
        }
    }
}
