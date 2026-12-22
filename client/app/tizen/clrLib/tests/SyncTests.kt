import Quay.FakeSync.FakeSync
import com.powersync.PowerSyncDatabase
import com.powersync.connectors.PowerSyncBackendConnector
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.sync.SyncOptions
import com.powersync.sync.SyncStatusData
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import quay.data.repository.OfflineFirstLibraryRepository
import kotlin.time.Duration.Companion.milliseconds

private val QUICK = SyncOptions(crudThrottle = 20.milliseconds, retryDelay = 100.milliseconds)

/** Uploads into [uploaded], as "PUT people/a", and signs in to [sync] with a new token of [user] each time it is asked. */
private class Connector(private val sync: FakeSync, private val user: String) : PowerSyncBackendConnector() {
    val uploaded = mutableListOf<String>()
    var tokens = 0
    var refuseUploads = 0

    override suspend fun fetchCredentials(): PowerSyncCredentials {
        tokens++
        return PowerSyncCredentials(sync.Url, "$user-$tokens")
    }

    override suspend fun uploadData(database: PowerSyncDatabase) {
        while (true) {
            val transaction = database.getNextCrudTransaction() ?: return
            if (refuseUploads > 0) {
                refuseUploads--
                error("The server is busy")
            }
            uploaded += transaction.crud.map { "${it.op.name} ${it.table}/${it.id}" }
            // As Quay's server does: what was uploaded comes back through the sync.
            transaction.crud.forEach { sync.Put("profile:$user", it.table, it.id, checkNotNull(it.opData).jsonValues.toString()) }
            transaction.complete(null)
        }
    }
}

private suspend fun withSync(body: suspend (FakeSync) -> Unit) {
    val sync = FakeSync()
    try {
        body(sync)
    } finally {
        sync.Dispose()
    }
}

private suspend fun until(what: String, met: suspend () -> Boolean) {
    repeat(500) {
        if (met()) return
        delay(20.milliseconds)
    }
    throw AssertionError("Not within 10 s: $what")
}

private suspend fun PowerSyncDatabase.names(): String =
    getAll("SELECT name FROM people ORDER BY id") { it.getString(0).orEmpty() }.joinToString(",")

private suspend fun PowerSyncDatabase.status(met: (SyncStatusData) -> Boolean): SyncStatusData = currentStatus.asFlow().first(met)

private fun FakeSync.person(id: String, name: String, bucket: String = "library") = Put(bucket, "people", id, """{"name":"$name"}""")

@Suppress("LongMethod") // One test after the other.
internal fun syncTests() {
    test("the first sync, then live changes over the same stream") { dir ->
        withSync { sync ->
            repeat(250) { sync.person("p$it", "n$it") }
            withPowerSync(dir) { db ->
                val connector = Connector(sync, "ann")
                db.connect(connector, QUICK)
                db.waitForFirstSync()
                assertEquals(250L, db.count("people"))
                val status = db.status { it.connected && !it.downloading }
                assertEquals(true, status.hasSynced)
                assertEquals(true, status.lastSyncedAt != null)

                sync.person("p0", "Grüße 🎬")
                sync.Remove("library", "people", "p1")
                until("a live change") { db.count("people") == 249L }
                assertEquals("Grüße 🎬", db.get("SELECT name FROM people WHERE id = 'p0'") { it.getString(0).orEmpty() })
                assertEquals(1, sync.StreamCount, "streams")
                assertEquals(null, db.getNextCrudTransaction(), "what was synced isn't uploaded")
            }
            until("the stream's end after close()") { sync.OpenStreams == 0 }
        }
    }

    test("synced rows reach Quay's repositories", DotKtBugs.X64_TYPESPEC) { dir ->
        withSync { sync ->
            withPowerSync(dir) { db ->
                withQuay(db) { quay ->
                    val library = OfflineFirstLibraryRepository(quay)
                    assertEquals(0, library.watchLibrary().first().size)
                    db.connect(Connector(sync, "ann"), QUICK)
                    db.waitForFirstSync()
                    sync.Put(
                        "library",
                        "titles",
                        "t1",
                        """{"kind":"movie","tmdb_id":42,"original_title":"Grüße","original_language":"de","name":"{\"de\":\"Grüße\"}",""" +
                            """"overview":"{}","tagline":"{}","genres":"[{\"en\":\"Drama\"}]","year":2026,"poster":"{}","logo":"{}",""" +
                            """"fetched_at":"2026-12-13 04:00:00.123456+00","added_at":"2026-12-13 04:00:00+00","updated_at":"2026-12-13 04:00:00+00"}""",
                    )
                    assertEquals("Grüße", library.watchLibrary().first { it.isNotEmpty() }.single().originalTitle)
                }
            }
        }
    }

    test("uploads what was written offline, then takes the server's version") { dir ->
        withSync { sync ->
            withPowerSync(dir) { db ->
                db.execute("INSERT INTO people(id, name) VALUES ('a', 'offline')")
                val connector = Connector(sync, "ann")
                connector.refuseUploads = 1
                db.connect(connector, QUICK)
                db.status { it.uploadError != null }
                until("the upload") { connector.uploaded.size == 1 }
                db.execute("INSERT INTO people(id, name) VALUES ('b', 'online')")
                until("the second upload") { connector.uploaded.size == 2 }
                assertEquals(listOf("PUT people/a", "PUT people/b"), connector.uploaded)
                until("the write checkpoint") { sync.WriteCheckpoints >= 1 && db.count("ps_crud") == 0L }
                db.status { it.uploadError == null && !it.uploading }

                sync.person("a", "from the server", "profile:ann")
                until("the server's version") { db.names() == "from the server,online" }
            }
        }
    }

    test("fetches a new token when the service refuses the old one") { dir ->
        withSync { sync ->
            withPowerSync(dir) { db ->
                val connector = Connector(sync, "ann")
                sync.Expire("ann-1")
                db.connect(connector, QUICK)
                db.waitForFirstSync()
                assertEquals("ann-1,ann-2", sync.Tokens)

                sync.Expire("ann-2")
                sync.person("a", "after expiry")
                until("a sync with the third token") { db.names() == "after expiry" }
                assertEquals("ann-1,ann-2,ann-3", sync.Tokens)

                // Announced early, so that the stream changes over without an error.
                sync.SendLine("""{"token_expires_in":10}""")
                until("a stream with the fourth token") { sync.Tokens.endsWith("ann-4") }
                sync.person("b", "after renewal")
                until("a sync with the fourth token") { db.names() == "after expiry,after renewal" }
                assertEquals(4, connector.tokens)
            }
        }
    }

    test("reconnects after the network was gone, and only fetches what is missing") { dir ->
        withSync { sync ->
            repeat(20) { sync.person("p$it", "n") }
            withPowerSync(dir) { db ->
                val connector = Connector(sync, "ann")
                db.connect(connector, QUICK)
                db.waitForFirstSync()
                db.status { it.connected }

                sync.Offline = true
                db.status { !it.connected && it.downloadError != null }
                sync.person("q", "meanwhile")
                db.execute("INSERT INTO people(id, name) VALUES ('w', 'written offline')")
                delay(300.milliseconds)
                assertEquals(21L, db.count("people"), "the data stays")

                sync.Offline = false
                until("catching up") { db.count("people") == 22L && connector.uploaded.size == 1 }
                db.status { it.connected && it.downloadError == null }
                until("the upload's return") { sync.SentOperations == 22L }
            }
            // The next start resumes too.
            val sent = sync.SentOperations
            withPowerSync(dir) { db ->
                until("the database") { db.currentStatus.hasSynced == true }
                sync.person("r", "after the restart")
                db.connect(Connector(sync, "ann"), QUICK)
                until("the change since") { db.count("people") == 23L }
                assertEquals(sent + 1, sync.SentOperations)
            }
        }
    }

    test("two profiles at once keep their rows and streams apart") { dir ->
        withSync { sync ->
            sync.person("s", "shared")
            sync.person("a", "ann's", "profile:ann")
            sync.person("b", "bob's", "profile:bob")
            withPowerSync(dir, filename = "ann.db") { ann ->
                withPowerSync(dir, filename = "bob.db") { bob ->
                    ann.connect(Connector(sync, "ann"), QUICK)
                    bob.connect(Connector(sync, "bob"), QUICK)
                    ann.waitForFirstSync()
                    bob.waitForFirstSync()
                    assertEquals("ann's,shared", ann.names())
                    assertEquals("bob's,shared", bob.names())
                    ann.disconnect()
                    until("one stream left") { sync.OpenStreams == 1 }
                    sync.person("t", "later")
                    until("bob's change") { bob.names() == "bob's,shared,later" }
                    assertEquals("ann's,shared", ann.names())
                }
            }
        }
    }

    test("disconnects, connects again, and clears everything") { dir ->
        withSync { sync ->
            sync.person("a", "one")
            withPowerSync(dir) { db ->
                db.connect(Connector(sync, "ann"), QUICK)
                db.waitForFirstSync()
                db.disconnect()
                until("no stream") { sync.OpenStreams == 0 }
                assertEquals(false, db.currentStatus.connected)
                sync.person("b", "two")
                delay(200.milliseconds)
                assertEquals("one", db.names())
                db.connect(Connector(sync, "ann"), QUICK)
                until("catching up") { db.names() == "one,two" }
                db.disconnectAndClear()
                assertEquals("", db.names())
                assertEquals(false, db.currentStatus.hasSynced)
            }
        }
    }
}
