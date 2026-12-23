import Quay.FakeServer.TestLibrary
import Quay.FakeSync.FakeSync
import app.cash.sqldelight.async.coroutines.awaitAsList
import com.powersync.PowerSyncException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import quay.data.di.ActiveProfileHost
import quay.data.model.ProfileId
import quay.data.model.TitleId
import quay.data.model.WatchProgress
import quay.data.model.progressSlotId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.data.sync.QuayConnectionFactory
import quay.data.sync.syncWhileInUse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Quay's server with the sync service that belongs to it. */
private suspend fun withSyncedQuay(body: suspend (Quay, FakeSync) -> Unit) = withQuay { quay ->
    val sync = FakeSync()
    quay.server.Sync = sync
    try {
        body(quay, sync)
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

private suspend fun ActiveProfileHost.progress(profile: String = ALICE): List<WatchProgress> =
    progressRepository.watchProfileProgress(ProfileId(profile)).first()

private suspend fun ActiveProfileHost.names(): String =
    libraryRepository.watchLibrary().first().map { it.originalTitle }.sorted().joinToString(",")

private suspend fun ActiveProfileHost.waiting(): Boolean = checkNotNull(activeStore).powerSync.getNextCrudTransaction() != null

private fun FakeSync.title(id: String, name: String, bucket: String = "library") = Put(
    bucket,
    "titles",
    id,
    """{"kind":"movie","tmdb_id":42,"original_title":"$name","original_language":"de","name":"{\"de\":\"$name\"}","overview":"{}",""" +
        """"tagline":"{}","genres":"[]","year":2026,"poster":"{}","logo":"{}","fetched_at":"2026-12-13 04:00:00.123456+00",""" +
        """"added_at":"2026-12-13 04:00:00+00","updated_at":"2026-12-13 04:00:00+00"}""",
)

/** As another device of Alice's saves it. */
private fun FakeSync.progress(position: Double) = Put(
    "profile:alice",
    "progress",
    progressSlotId(ProfileId(ALICE), TitleId(TITLE), null),
    """{"profile_id":"$ALICE","title_id":"$TITLE","position_seconds":$position,"duration_seconds":8160.0,"watched":0,""" +
        """"duration_updated_at":"2026-12-22 11:00:00+00","created_at":"2026-12-22 10:00:00+00","updated_at":"2026-12-22 11:00:00+00"}""",
)

@Suppress("LongMethod") // One test after the other.
internal fun syncTests() {
    test("saved progress uploads by itself, again after failures, and only once", DotKtBugs.X64_TYPESPEC) { dir ->
        withSyncedQuay { quay, sync ->
            quay.signIn()
            // Refused for now (503) and too early (429): the same operation has to come again.
            quay.server.FailNext("uploadSyncTransaction", 503)
            quay.server.FailNext("uploadSyncTransaction", 429)
            withProfile(quay, dir) { host ->
                host.save(61.0)
                until("the upload") { !host.waiting() }
                // A variable, because DotKt calls a C# method's string as a CharSequence without making it one.
                val bodies: String = quay.server.Bodies("uploadSyncTransaction")
                val sent = bodies.split("\n")
                assertEquals(3, sent.size)
                assertEquals(1, sent.toSet().size, "the same operation")
                until("its return through the sync") { sync.SentOperations == 1L }
                assertEquals(listOf(61.0), host.progress().map { it.positionSeconds })

                sync.progress(500.0)
                until("another device's progress") { host.progress().single().positionSeconds == 500.0 }
                assertEquals(3, quay.server.RequestCount("uploadSyncTransaction"), "what was synced isn't uploaded")
            }
        }
    }

    test("progress saved with an ended session waits for the next one", DotKtBugs.X64_TYPESPEC) { dir ->
        withSyncedQuay { quay, _ ->
            quay.signIn()
            withProfile(quay, dir) { host ->
                until("a connection") { checkNotNull(host.activeStore).powerSync.currentStatus.connected }
                quay.server.ExpireSessions()
                host.save(61.0)
                until("a refused upload") { quay.server.RequestCount("uploadSyncTransaction") > 1 }
                assertEquals(true, host.waiting())
                quay.signIn()
                until("the upload") { !host.waiting() }
                assertEquals(listOf(61.0), host.progress().map { it.positionSeconds })
            }
        }
    }

    test("drops progress the server refuses for good, and goes on", DotKtBugs.X64_TYPESPEC) { dir ->
        withSyncedQuay { quay, _ ->
            quay.signIn()
            val rejected = mutableListOf<Int>()
            quay.server.FailNext("uploadSyncTransaction", 422)
            withProfile(quay, dir, { rejected += it }) { host ->
                host.save(1.0)
                until("the refusal") { rejected.size == 1 && !host.waiting() }
                host.save(2.5, watched = true)
                until("the next upload") { !host.waiting() }
                assertEquals(listOf(422), rejected)
                assertEquals(2, quay.server.RequestCount("uploadSyncTransaction"))
                assertEquals(listOf(2.5), host.progress().map { it.positionSeconds })
            }
        }
    }

    test("a paused profile has no stream, and catches up when it goes on", DotKtBugs.X64_TYPESPEC) { dir ->
        withSyncedQuay { quay, sync ->
            quay.signIn()
            sync.title("a", "one")
            withProfile(quay, dir) { host ->
                until("the first sync") { host.names() == "one" }
                host.setSyncPaused(true)
                until("no stream") { sync.OpenStreams == 0 }
                sync.title("b", "two")
                host.save(61.0)
                delay(300.milliseconds)
                assertEquals("one", host.names())
                assertEquals(0, quay.server.RequestCount("uploadSyncTransaction"))
                host.setSyncPaused(false)
                until("catching up") { host.names() == "one,two" && !host.waiting() }
            }
        }
    }

    test("out of sight, a profile uploads what was saved last, then pauses, and catches up once in sight", DotKtBugs.X64_TYPESPEC) { dir ->
        withSyncedQuay { quay, sync ->
            quay.signIn()
            sync.title("a", "one")
            withProfile(quay, dir) { host ->
                val inUse = MutableStateFlow(true)
                val pausing = CoroutineScope(Dispatchers.Default).launch { host.syncWhileInUse(inUse, 1.seconds) { throw it } }
                until("the first sync") { host.names() == "one" }
                inUse.value = false
                host.save(61.0)
                until("the upload") { !host.waiting() }
                val bodies: String = quay.server.Bodies("uploadSyncTransaction")
                assertEquals(true, "61" in bodies, "the position: $bodies")
                assertEquals(1, sync.OpenStreams, "streams right after")
                until("the pause") { sync.OpenStreams == 0 }
                sync.title("b", "two")
                host.save(75.0)
                delay(300.milliseconds)
                assertEquals("one", host.names())
                assertEquals(true, host.waiting(), "a write waits")
                inUse.value = true
                until("catching up") { host.names() == "one,two" && !host.waiting() }
                pausing.cancel()
            }
        }
    }

    test("a short look at another app doesn't interrupt the stream", DotKtBugs.X64_TYPESPEC) { dir ->
        withSyncedQuay { quay, sync ->
            quay.signIn()
            sync.title("a", "one")
            withProfile(quay, dir) { host ->
                val inUse = MutableStateFlow(true)
                val pausing = CoroutineScope(Dispatchers.Default).launch { host.syncWhileInUse(inUse, 500.milliseconds) { throw it } }
                until("the first sync") { host.names() == "one" }
                inUse.value = false
                delay(100.milliseconds)
                inUse.value = true
                delay(1.seconds)
                assertEquals(1, sync.OpenStreams)
                assertEquals(1, sync.StreamCount)
                pausing.cancel()
            }
        }
    }

    test("autoplay is on until it is turned off, which reaches the profile's other devices and comes back from them", DotKtBugs.X64_TYPESPEC) { dir ->
        withSyncedQuay { quay, sync ->
            quay.signIn()
            withProfile(quay, dir) { host ->
                val autoplay = checkNotNull(host.activeStore).autoplayNext
                assertEquals(true, autoplay.enabled.first(), "at first")
                assertEquals(true, autoplay.set(false), "saved")
                assertEquals(false, autoplay.enabled.first(), "right after")
                val body: String = quay.server.Bodies("putProfileSettings")
                assertEquals(true, "\"autoplayNext\":false" in body, "asked: $body")
                until("its return through the sync") { sync.SentOperations == 1L }
                assertEquals(false, autoplay.enabled.first(), "synced")
                TestLibrary.Profile(sync, "alice", true) // another device
                until("the other device's choice") { autoplay.enabled.first() }
                quay.server.FailNext("putProfileSettings", 503)
                assertEquals(false, autoplay.set(false), "saved without the server")
                assertEquals(false, autoplay.enabled.first(), "holds on this device")
            }
        }
    }

    // As core/data's ClosedProfileQueriesTest: signing out closes the database while its pages are still on screen.
    test("a query on a closed profile is cancelled, a write still fails", DotKtBugs.X64_TYPESPEC) { dir ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = ProfileSyncStore.openLocal(ProfileId("p"), QuayConnectionFactory(dir), scope, ProfileSyncStoreOptions(dbDirectory = dir))
            val database = store.session.database
            store.close()
            val query = assertFails { database.titlesQueries.selectShowEpisodes("t").awaitAsList() }
            assertEquals(true, query is CancellationException, "the query is cancelled: $query")
            val write = assertFails {
                database.progressQueries.saveSlot(
                    id = "s",
                    profileId = "p",
                    titleId = "t",
                    episodeId = null,
                    positionSeconds = 1.0,
                    durationSeconds = null,
                    now = Instant.parse("2026-12-17T08:00:00Z"),
                    watched = false,
                )
            }
            assertEquals(true, write is PowerSyncException, "the write fails: $write")
        } finally {
            scope.cancel()
        }
    }

    test("TV: each profile syncs its own data, and signing out ends that", DotKtBugs.X64_TYPESPEC) { dir ->
        withSyncedQuay { quay, sync ->
            sync.title("s", "shared")
            sync.title("a", "Alice's", "profile:alice")
            sync.title("b", "Bob's", "profile:bob")
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                quay.server.AnswerNextPoll("approved")
                tv.signInByPhone()
                until("Alice's library") { tv.host.names() == "Alice's,shared" }
                tv.host.save(61.0)
                until("Alice's upload") { !tv.host.waiting() }

                tv.auth.addProfile()
                until("the end of Alice's stream") { sync.OpenStreams == 0 }
                quay.server.AnswerNextPoll("approved-bob")
                tv.signInByPhone()
                until("Bob's library") { tv.host.names() == "Bob's,shared" }
                assertEquals(0, tv.host.progress().size, "Alice's progress")
                assertEquals(1, sync.OpenStreams)
            }
            until("the end of all streams") { sync.OpenStreams == 0 }

            // Without the network, each has what was there.
            sync.Offline = true
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                tv.auth.choose(tv.profile(ALICE))
                assertEquals("Alice's,shared", tv.host.names())
                assertEquals(listOf(61.0), tv.host.progress().map { it.positionSeconds })
                sync.title("c", "Coming back")
                sync.Offline = false
                until("Alice's news") { tv.host.names() == "Alice's,Coming back,shared" }

                tv.auth.signOut(tv.profile(ALICE))
                until("the end of Alice's stream") { sync.OpenStreams == 0 }
                assertEquals("", tv.host.names())
                val streams = sync.StreamCount
                delay(300.milliseconds)
                assertEquals(streams, sync.StreamCount, "nothing connects again")
            }
        }
    }
}
