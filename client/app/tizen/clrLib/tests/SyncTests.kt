import Quay.FakeSync.FakeSync
import com.powersync.DatabaseDriverFactory
import com.powersync.PowerSyncDatabase
import com.powersync.connectors.PowerSyncBackendConnector
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.sync.SyncClientConfiguration
import com.powersync.sync.SyncOptions
import com.powersync.sync.SyncStatusData
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import quay.data.repository.OfflineFirstLibraryRepository
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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

private suspend fun PowerSyncDatabase.status(what: String, met: (SyncStatusData) -> Boolean): SyncStatusData {
    val status = withTimeoutOrNull(10.seconds) { currentStatus.asFlow().first(met) }
    return status ?: throw AssertionError("Not within 10 s: $what, but $currentStatus")
}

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
                val status = db.status("connected") { it.connected && !it.downloading }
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
                db.status("the refused upload") { it.uploadError != null }
                until("the upload") { connector.uploaded.size == 1 }
                db.execute("INSERT INTO people(id, name) VALUES ('b', 'online')")
                until("the second upload") { connector.uploaded.size == 2 }
                assertEquals(listOf("PUT people/a", "PUT people/b"), connector.uploaded)
                until("the write checkpoint") { sync.WriteCheckpoints >= 1 && db.count("ps_crud") == 0L }
                db.status("uploaded") { it.uploadError == null && !it.uploading }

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
                db.status("connected") { it.connected }

                sync.Offline = true
                db.status("offline") { !it.connected && it.downloadError != null }
                sync.person("q", "meanwhile")
                db.execute("INSERT INTO people(id, name) VALUES ('w', 'written offline')")
                delay(300.milliseconds)
                assertEquals(21L, db.count("people"), "the data stays")

                sync.Offline = false
                until("catching up") { db.count("people") == 22L && connector.uploaded.size == 1 }
                db.status("online again") { it.connected && it.downloadError == null }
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

    test("notices that nothing arrives any more, although the connection stays open") { dir ->
        withSync { sync ->
            sync.person("a", "one")
            // 40 s by default, which stays below the service's own sign of life every 20 s.
            val options = SyncOptions(
                crudThrottle = 20.milliseconds,
                retryDelay = 100.milliseconds,
                clientConfiguration = SyncClientConfiguration.ExtendedConfig { install(HttpTimeout) { socketTimeoutMillis = 1500 } },
            )
            withPowerSync(dir) { db ->
                db.connect(Connector(sync, "ann"), options)
                db.waitForFirstSync()
                delay(2.seconds)
                assertEquals(1, sync.StreamCount, "streams, as the service shows that it is there")
                sync.Silent = true
                db.status("the timeout") { !it.connected && it.downloadError != null }
                sync.person("b", "two")
                sync.Silent = false
                until("catching up") { db.names() == "one,two" }
                db.status("connected") { it.connected && it.downloadError == null }
            }
        }
    }

    test("takes a large stream only as fast as it stores it") { dir ->
        withSync { sync ->
            withPowerSync(dir) { db ->
                db.connect(Connector(sync, "ann"), QUICK)
                db.waitForFirstSync()
                val text = "x".repeat(256 * 1024)
                val total = 160L * text.length
                db.writeLock { // Nothing can be stored now.
                    repeat(160) { sync.person("p$it", text) }
                    var sent = -1L
                    runBlocking {
                        until("a pause in the stream") { delay(300.milliseconds); (sync.SentBytes == sent).also { sent = sync.SentBytes } }
                    }
                    assertEquals(true, sent < total / 2, "$sent of $total bytes left the service")
                }
                until("everything") { db.count("people") == 160L }
                assertEquals(total, db.get("SELECT sum(length(name)) FROM people") { it.getLong(0) ?: 0L })
                assertEquals(1, sync.StreamCount, "streams")
            }
        }
    }

    test("the end of the app's scope ends the stream, and the database opens again") { dir ->
        withSync { sync ->
            sync.person("a", "one")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val left = PowerSyncDatabase(DatabaseDriverFactory(dir), QUAY_SCHEMA, "quay_local.db", scope)
            left.connect(Connector(sync, "ann"), QUICK)
            left.waitForFirstSync()
            until("a stream") { sync.OpenStreams == 1 }
            scope.cancel()
            until("the stream's end") { sync.OpenStreams == 0 }
            left.close()
            sync.person("b", "two")
            withPowerSync(dir) { db ->
                assertEquals("one", db.names())
                db.connect(Connector(sync, "ann"), QUICK)
                until("catching up") { db.names() == "one,two" }
            }
        }
    }
}
