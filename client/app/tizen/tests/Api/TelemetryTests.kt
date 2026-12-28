import Quay.FakeServer.FakeQuay
import Quay.FakeServer.FakeSentry
import System.IO.Directory
import System.IO.File
import System.IO.Path
import System.IO.SearchOption
import System.Threading.ManualResetEvent
import System.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import quay.data.profiles.SavedProfile
import quay.data.profiles.SavedProfiles
import quay.telemetry.Telemetry
import quay.test.places
import quay.tizen.auth.TizenAuthState
import quay.tizen.telemetry.SendTimes
import quay.tizen.telemetry.TizenTelemetry
import quay.tizen.telemetry.TvDevice
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

private val AT_ONCE = SendTimes(first = 0.milliseconds, again = 200.milliseconds, replayAgain = 200.milliseconds)
private val NEVER = SendTimes(first = 60.minutes)

/** Late enough to do something before, and soon enough to wait for that nothing is sent. */
private val SOON = SendTimes(first = 3_000.milliseconds, again = 200.milliseconds)
private val AFTER_SOON = 4_000.milliseconds

internal val DEVICE = TvDevice("Wohnzimmer Ä", "QE55S90D")

/** One run of the app: its reports, with whoever [tv] signs in. A picture's code is its first byte. */
internal suspend fun reporting(dir: String, times: SendTimes = AT_ONCE, tv: Tv? = null, body: suspend (TizenTelemetry) -> Unit) =
    reporting(dir, times, tv?.auth?.state, body)

internal suspend fun reporting(dir: String, times: SendTimes, states: Flow<TizenAuthState>?, body: suspend (TizenTelemetry) -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val telemetry = TizenTelemetry(dir, "0.4.0", scope, times, DEVICE, encode = { byteArrayOf(it.pixels[0]) })
    try {
        telemetry.startSaved()
        if (states != null) scope.launch { telemetry.follow(states) }
        body(telemetry)
    } finally {
        // As when the process ends: closing the reporter would forget what wasn't sent.
        scope.cancel()
    }
}

private suspend fun until(what: String, condition: () -> Boolean) {
    repeat(500) {
        if (condition()) return
        delay(20.milliseconds)
    }
    throw AssertionError("Not after 10 seconds: $what")
}

private fun folder(dir: String) = Path.Combine(dir, "reports")

/** Until the server's Sentry is in use, and kept for the next start. */
internal suspend fun untilInUse(dir: String) = until("the server's Sentry is in use") {
    Directory.Exists(folder(dir)) && Directory.GetDirectories(folder(dir)).size == 1 && File.Exists(Path.Combine(dir, "telemetry.json"))
}

private fun files(dir: String, pattern: String = "*"): Array<String> =
    if (Directory.Exists(folder(dir))) Directory.GetFiles(folder(dir), pattern, SearchOption.AllDirectories) else emptyArray()

internal fun waiting(dir: String): Int = files(dir).size

/** The one folder in which the reports to the Sentry in use wait. */
private fun project(dir: String): String = Directory.GetDirectories(folder(dir)).single()

/**
 * The folder for the app's next start, with what the last run in [dir] left. The reporter of that run is still in this process, and
 * deletes its own folder when the next one starts.
 */
private fun nextStart(dir: String): String {
    val next = Directory.CreateDirectory(Path.Combine(dir, "next")).FullName
    Directory.CreateDirectory(Path.Combine(folder(next), Path.GetFileName(project(dir)).orEmpty()))
    for (file in files(dir)) File.Copy(file, Path.Combine(folder(next), Path.GetRelativePath(folder(dir), file)))
    File.Copy(Path.Combine(dir, "telemetry.json"), Path.Combine(next, "telemetry.json"))
    return next
}

internal fun FakeSentry.item(type: String, number: Int = 0): JsonObject = Json.parseToJsonElement(Items(type)[number]).jsonObject

internal fun JsonObject.at(vararg path: String): String? {
    var next: JsonObject = this
    for (name in path.dropLast(1)) next = next[name]?.jsonObject ?: return null
    return (next[path.last()] as? JsonPrimitive)?.content
}

internal suspend fun withSentry(body: suspend (FakeQuay, FakeSentry) -> Unit) = withQuay { quay ->
    val sentry = FakeSentry(0)
    try {
        quay.server.SentryDsn = sentry.Dsn
        body(quay.server, sentry)
        assertEquals(null, sentry.Problem, "what Sentry says")
    } finally {
        Telemetry.use(null)
        sentry.Dispose()
    }
}

/** Neither the profile's [name], in any way it can be written, nor what the server signs it in with. */
internal fun expectNoName(sentry: FakeSentry, name: String, what: String) {
    val all: String = sentry.All
    val inAddress: String = Uri.EscapeDataString(name)
    for (form in listOf(name, inAddress, inAddress.replace("%20", "+"), "LOGIN", "user.name")) {
        if (all.contains(form, ignoreCase = true)) throw AssertionError("The reports $what have \"$form\": $all")
    }
}

internal fun lost(): Throwable = try {
    error("https://quay.example/stream/SECRET/x.m3u8?token=SECRET failed")
} catch (e: IllegalStateException) {
    RuntimeException("no picture", e)
}

internal fun telemetryTests() {
    test("a server without a Sentry gets no reports, and none are kept") { dir ->
        withQuay { quay ->
            withTv(quay.server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    until("the server is asked") { quay.server.RequestCount("getClientConfig") == 1 }
                    delay(200.milliseconds)
                    Telemetry.problem("kind", "title")
                    telemetry.crashed(lost())
                    FakeSentry.CrashHost(dir)
                    assertEquals(false, Directory.Exists(folder(dir)), "the folder for reports")
                    assertEquals(false, File.Exists(Path.Combine(dir, "telemetry.json")), "a saved Sentry")
                }
            }
        }
    }
    test("how the app is used is reported under the profile's name") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { _ ->
                    untilInUse(dir)
                    Telemetry.distribution("usage.search", 1.0, "none", mapOf("query" to "alice in wonderland"))
                    until("it arrives") { sentry.Items("trace_metric").size == 1 }
                    val metric = sentry.item("trace_metric").getValue("items").jsonArray.single().jsonObject
                    val attributes = metric.getValue("attributes").jsonObject
                    assertEquals("alice in wonderland", attributes.at("query", "value"))
                    assertEquals("alice", attributes.at("user.name", "value")?.lowercase())
                }
            }
        }
    }
    test("playback and errors are reported, with the profile's id and without secrets") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    Telemetry.distribution("playback.stall", 250.0, Telemetry.MILLISECONDS, mapOf("slow" to true, "position_s" to 12L))
                    Telemetry.problem("playback.stall", "Playback stalled", mapOf("slow" to true, "detail" to "/stream/SECRET/x"))
                    telemetry.failed(lost(), how = "background")
                    // The same one again, as if it came with every picture.
                    repeat(5) { telemetry.failed(lost(), how = "background") }
                    until("all three arrive") { sentry.Items("event").size == 2 && sentry.Items("trace_metric").size == 1 }

                    val metric = sentry.item("trace_metric").getValue("items").jsonArray.single().jsonObject
                    assertEquals("playback.stall", metric.at("name"))
                    assertEquals("distribution", metric.at("type"))
                    assertEquals("millisecond", metric.at("unit"))
                    assertEquals(250.0, metric.at("value")?.toDouble())
                    val attributes = metric.getValue("attributes").jsonObject
                    assertEquals(JsonPrimitive(true), attributes.getValue("slow").jsonObject["value"])
                    assertEquals("integer", attributes.at("position_s", "type"))
                    assertEquals(ALICE, attributes.at("user.id", "value"))
                    assertEquals("quay-tv@0.4.0", attributes.at("sentry.release", "value"))
                    assertEquals("Wohnzimmer Ä", attributes.at("device.name", "value"))
                    assertEquals("QE55S90D", attributes.at("device.model", "value"))

                    val events = listOf(sentry.item("event", 0), sentry.item("event", 1))
                    val problem = events.single { "message" in it }
                    assertEquals("Playback stalled", problem.at("message", "message"))
                    assertEquals("warning", problem.at("level"))
                    assertEquals("true", problem.at("tags", "slow"))
                    assertEquals("/stream/[redacted]/x", problem.at("tags", "detail"))
                    assertEquals("test", problem.at("environment"))

                    val failure = events.single { "exception" in it }
                    assertEquals("error", failure.at("level"))
                    assertEquals(ALICE, failure.at("user", "id"))
                    assertEquals(setOf("id"), failure.getValue("user").jsonObject.keys, "what is said about the user")
                    assertEquals("Wohnzimmer Ä", failure.at("contexts", "device", "name"))
                    assertEquals("QE55S90D", failure.at("contexts", "device", "model"))
                    assertEquals(null, failure.at("contexts", "replay", "replay_id"), "a replay, of which there is none")
                    val values = failure.getValue("exception").jsonObject.getValue("values").jsonArray.map { it.jsonObject }
                    assertEquals(2, values.size, "the error and its cause")
                    assertEquals("https://quay.example/stream/[redacted]/x.m3u8?token=[redacted] failed", values[0].at("value"))
                    assertEquals("no picture", values[1].at("value"))
                    assertEquals("true", values[1].at("mechanism", "handled"))
                    val frames = values[0].getValue("stacktrace").jsonObject.getValue("frames").jsonArray.map { it.jsonObject }
                    if (frames.none { it.at("function").orEmpty().contains("lost") }) throw AssertionError("Where it happened is missing: $frames")
                    val all: String = sentry.All
                    if ("SECRET" in all) throw AssertionError("A secret was sent")
                    until("nothing waits any more") { waiting(dir) == 0 }
                }
            }
        }
    }
    test("what ends the app is sent by its next start, before anyone is signed in and without asking the server") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, NEVER, tv) { telemetry ->
                    untilInUse(dir)
                    telemetry.crashed(lost())
                    assertEquals(1, waiting(dir), "reports when the app ends")
                }
            }
            val next = nextStart(dir)
            FakeSentry.CrashHost(next)
            assertEquals(2, waiting(next), "reports with the host's")
            val asked = server.RequestCount("getClientConfig")
            // At once, also when everything else waits: it may end soon again.
            reporting(next, NEVER) {
                until("both arrive") { sentry.Items("event").size == 2 }
                val events = listOf(sentry.item("event", 0), sentry.item("event", 1))
                assertEquals(listOf("fatal", "fatal"), events.map { it.at("level") })
                val values = events.map { it.getValue("exception").jsonObject.getValue("values").jsonArray.last().jsonObject }
                val host = values.single { it.at("type") == "InvalidOperationException" }
                assertEquals("no window here", host.at("value"))
                assertEquals("CrashHost", host.getValue("stacktrace").jsonObject.getValue("frames").jsonArray.last().jsonObject.at("function"))
                assertEquals("false", host.at("mechanism", "handled"))
                until("nothing waits any more") { waiting(next) == 0 }
                assertEquals(asked, server.RequestCount("getClientConfig"), "questions to the server")
            }
        }
    }
    test("while Sentry takes nothing, nobody waits for it, and only so much is kept") { dir ->
        withSentry { server, sentry ->
            sentry.Status = 503
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    telemetry.crashed(lost())
                    val start = TimeSource.Monotonic.markNow()
                    repeat(3) {
                        repeat(50) { Telemetry.problem("kind $it", "title", mapOf("text" to "x".repeat(500))) }
                        delay(500.milliseconds)
                    }
                    val callers = start.elapsedNow() - 1500.milliseconds
                    if (callers > 1500.milliseconds) throw AssertionError("150 reports held their callers up for $callers")
                    until("Sentry is asked again") { sentry.Requests >= 3 }
                    val kept = waiting(dir)
                    if (kept !in 20..41) throw AssertionError("$kept reports are kept")
                    sentry.Status = 200
                    until("the rest arrives") { waiting(dir) == 0 }
                    // The oldest, but an error.
                    val levels = sentry.Items("event").indices.map { sentry.item("event", it).at("level") }
                    if ("fatal" !in levels) throw AssertionError("The error was dropped")
                }
            }
        }
    }
    test("a folder for reports that no saved Sentry wants is gone after the start") { dir ->
        Directory.CreateDirectory(Path.Combine(folder(dir), "project"))
        FakeSentry.CrashHost(dir)
        assertEquals(1, waiting(dir), "what the host wrote")
        reporting(dir) { assertEquals(false, Directory.Exists(folder(dir)), "the folder for reports") }
    }
    test("reports end with the server's Sentry, and nothing is kept from then on") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, NEVER, tv) { telemetry ->
                    untilInUse(dir)
                    telemetry.failed(lost(), how = "background")
                }
                val next = nextStart(dir)
                assertEquals(1, waiting(next), "reports before the next start")
                server.SentryDsn = null
                reporting(next, NEVER, tv) { telemetry ->
                    until("what waited is gone") { !Directory.Exists(folder(next)) }
                    until("the Sentry is forgotten") { !File.Exists(Path.Combine(next, "telemetry.json")) }
                    telemetry.crashed(lost())
                    assertEquals(false, Directory.Exists(folder(next)), "the folder for reports")
                }
                assertEquals(0, sentry.Requests, "what the Sentry got")
            }
        }
    }
    test("another Sentry on the same server gets none of the reports to the first") { dir ->
        withSentry { server, first ->
            val second = FakeSentry(0)
            try {
                withTv(server, dir) { tv ->
                    tv.auth.start()
                    tv.signInByPhone()
                    reporting(dir, NEVER, tv) { telemetry ->
                        untilInUse(dir)
                        telemetry.failed(lost(), how = "old")
                    }
                    val next = nextStart(dir)
                    val old = project(next)
                    server.SentryDsn = second.Dsn
                    reporting(next, SOON, tv) {
                        until("the second is in use") { Directory.Exists(folder(next)) && Directory.GetDirectories(folder(next)).any { it != old } }
                        assertEquals(false, Directory.Exists(old), "the first one's folder")
                        assertEquals(0, waiting(next), "reports")
                        delay(AFTER_SOON)
                        assertEquals(0, first.Requests, "what the first got")
                    }
                    until("the second is saved") {
                        val saved: String = File.ReadAllText(Path.Combine(next, "telemetry.json"))
                        // In a variable too: DotKt can't use a string right from .NET as a CharSequence.
                        val address: String = second.Dsn
                        address in saved
                    }
                    // As if the first one's folder couldn't have been deleted.
                    val last = nextStart(next)
                    Directory.CreateDirectory(Path.Combine(folder(last), "first"))
                    File.WriteAllText(Path.Combine(folder(last), "first", "1.fatal"), "old")
                    // The host can't know whose folder is whose.
                    FakeSentry.CrashHost(last)
                    assertEquals(1, waiting(last), "files with two folders")
                    reporting(last) { telemetry ->
                        assertEquals(false, Directory.Exists(Path.Combine(folder(last), "first")), "a folder that was left")
                        telemetry.failed(lost(), how = "new")
                        until("the new one arrives") { second.Items("event").size == 1 }
                        val all: String = second.All
                        assertEquals(false, "\"old\"" in all, "an old report arrived")
                    }
                    assertEquals(0, first.Requests, "what the first got")
                    assertEquals(null, second.Problem, "what the second says")
                }
            } finally {
                Telemetry.use(null)
                second.Dispose()
            }
        }
    }
    test("moving to another server takes no reports along") { dir ->
        withSentry { server, sentry ->
            withSentry { other, otherSentry ->
                val there = Directory.CreateDirectory(Path.Combine(dir, "there")).FullName
                withTv(server, dir) { tv ->
                    tv.auth.start()
                    tv.signInByPhone()
                    withTv(other, there) { otherTv ->
                        otherTv.auth.start()
                        otherTv.signInByPhone()
                        val states = MutableStateFlow(tv.auth.state.value)
                        reporting(dir, SOON, states) { telemetry ->
                            untilInUse(dir)
                            val old = project(dir)
                            telemetry.failed(lost(), how = "old")
                            assertEquals(1, waiting(dir), "reports")
                            val late = Late()
                            Telemetry.problem("late", "title", mapOf("value" to late))
                            late.untilAsked()
                            states.value = otherTv.auth.state.value
                            until("the other server's Sentry is in use") {
                                Directory.Exists(folder(dir)) && Directory.GetDirectories(folder(dir)).any { it != old }
                            }
                            assertEquals(false, Directory.Exists(old), "the first one's folder")
                            assertEquals(0, waiting(dir), "reports")
                            // As if the folder couldn't have been deleted, while a report was being written.
                            Directory.CreateDirectory(old)
                            late.goOn()
                            delay(AFTER_SOON)
                            assertEquals(0, waiting(dir), "reports that were too late")
                        }
                    }
                }
                assertEquals(0, sentry.Requests + otherSentry.Requests, "what both got")
            }
        }
    }
    test("an error that ends the app is kept, whatever was reported before") { dir ->
        withSentry { server, _ ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, NEVER, tv) { telemetry ->
                    untilInUse(dir)
                    for (a in 0..2) for (b in 0..2) for (c in 0..2) telemetry.failed(of(a, of(b, of(c, null))), how = "background")
                    assertEquals(20, waiting(dir), "of 27 different errors")
                    telemetry.crashed(of(0, of(0, of(0, null))))
                    assertEquals(1, files(dir, "*.fatal").size, "errors that ended the app")
                }
            }
        }
    }
    test("errors in the same function of a library are different when different code of Quay's calls it") { dir ->
        withSentry { server, _ ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, NEVER, tv) { telemetry ->
                    untilInUse(dir)
                    repeat(2) {
                        for (place in places) telemetry.failed(assertFails { place.fail() }, how = "background")
                    }
                    assertEquals(2, waiting(dir), "errors")
                }
            }
        }
    }
    test("a crash of the host that is only half written, and files of a start that ended halfway") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, NEVER, tv) { untilInUse(dir) }
            }
            val next = nextStart(dir)
            File.WriteAllText(Path.Combine(project(next), "host.crash"), "yesterday\nInvalidOperationException")
            File.WriteAllText(Path.Combine(project(next), "1.fatal.new"), "{\"half")
            reporting(next, NEVER) {
                until("it arrives") { sentry.Items("event").size == 1 }
                val error = sentry.item("event").getValue("exception").jsonObject.getValue("values").jsonArray.single().jsonObject
                assertEquals("InvalidOperationException", error.at("type"))
                assertEquals("", error.at("value"))
                until("nothing is left") { waiting(next) == 0 }
            }
            var last = next
            for (nothing in listOf("", "1", "1\n", "1\n \n\n")) {
                File.WriteAllText(Path.Combine(project(last), "host.crash"), nothing)
                val again = nextStart(last)
                val before = sentry.Items("event").size
                reporting(again) { telemetry ->
                    until("it is gone") { waiting(again) == 0 }
                    telemetry.failed(lost(), how = "after")
                    until("reports go on") { sentry.Items("event").size == before + 1 && waiting(again) == 0 }
                }
                last = again
            }
        }
    }
    test("an error with a long way to it is reported with the last calls") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    var error: Throwable? = null
                    repeat(5) { error = assertFails { aFunctionWithANameThatIsLongEnoughToFillAReportWithItsCallsSoonerThanMostWould(100, error) } }
                    telemetry.failed(checkNotNull(error), how = "background")
                    until("it arrives") { sentry.Items("event").size == 1 }
                    val values = sentry.item("event").getValue("exception").jsonObject.getValue("values").jsonArray
                    assertEquals(5, values.size, "errors")
                    val calls = values.map { it.jsonObject.getValue("stacktrace").jsonObject.getValue("frames").jsonArray.size }
                    if (calls.any { it !in 1..59 }) throw AssertionError("Calls: $calls")
                }
            }
        }
    }
    test("what the app can't start with is sent at once by its next start") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, NEVER, tv) { telemetry ->
                    untilInUse(dir)
                    telemetry.failedToStart(lost())
                    assertEquals(1, waiting(dir), "reports when the start failed")
                }
            }
            reporting(nextStart(dir), NEVER) {
                until("it arrives") { sentry.Items("event").size == 1 }
                val event = sentry.item("event")
                assertEquals("fatal", event.at("level"))
                val error = event.getValue("exception").jsonObject.getValue("values").jsonArray.last().jsonObject
                assertEquals("start", error.at("mechanism", "type"))
            }
        }
    }
    test("a report that can't be written doesn't end the ones after it") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    Telemetry.problem("bad", "title", mapOf("value" to Unprintable()))
                    telemetry.failed(Unprintable.Error(), how = "background")
                    telemetry.crashed(Unprintable.Error())
                    Telemetry.problem("good", "title")
                    until("the good one arrives") { sentry.Items("event").size == 1 }
                }
            }
        }
    }
    test("secrets that an error quotes from an answer are left out") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    val quoted = listOf(
                        """{"token": "SECRET\"SECRET", "title":"kept 1","body":"{\"password\":\"SECRET\"}","pollToken":"SECRET""",
                        """.....code":"SECRET", "statusCode":"kept 2", "videoCodec":"kept 3", "code":"PSYNC_S2103"}""",
                        """.....codeVerifier" : "SECRET"}""",
                        // Lines like these look like calls.
                        "at https://quay.example/stream/SECRET/x.m3u8?token=SECRET",
                        """at line 1 {"token":"SECRET"}""",
                    ).joinToString("\n")
                    telemetry.failed(IllegalStateException(quoted), how = "background")
                    // As kotlinx.serialization quotes an answer: the end of a secret without its name.
                    val answer = """{"title":"${"x".repeat(200)}","token":"${"SECRET".repeat(20)}"oops}"""
                    val unreadable = assertFails { Json.parseToJsonElement(answer) }
                    val message: String = unreadable.message.orEmpty()
                    if ("SECRET" !in message) throw AssertionError("Nothing to leave out: $message")
                    telemetry.failed(unreadable, how = "background")
                    until("both arrive") { sentry.Items("event").size == 2 }
                    val all: String = sentry.All
                    if ("SECRET" in all) throw AssertionError("A secret was sent: $all")
                    for (kept in listOf("kept 1", "kept 2", "kept 3", "PSYNC_S2103", "x.m3u8")) {
                        if (kept !in all) throw AssertionError("Too much was left out: $kept in $all")
                    }
                }
            }
        }
    }
    test("no report has a profile's name, wherever it comes from") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                val name = tv.signInByPhone().name
                val inAddress: String = Uri.EscapeDataString(name)
                val text = "kept before $name, /data/$name/x.db, https://quay.example/u/$inAddress?q=${inAddress.replace("%20", "+")} kept after"
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    val attributes = mapOf("video.title" to "kept title", "detail" to text)
                    Telemetry.distribution("playback.startup", 250.0, Telemetry.MILLISECONDS, attributes)
                    Telemetry.problem("playback.failure", "Playback failed: $text", attributes)
                    val answer = """{"username":"LOGIN","displayName":"LOGIN","display_name":"LOGIN"}"""
                    // The last line looks like a call.
                    telemetry.failed(RuntimeException(text, IllegalStateException("$answer\nat ${name.uppercase()} $text")), how = "background")
                    until("all three arrive") { sentry.Items("event").size == 2 && sentry.Items("trace_metric").size == 1 }
                }
                expectNoName(sentry, name, "of a run")
                val kept: String = sentry.All
                for (part in listOf("kept before", "kept after", "kept title", "x.db", ALICE)) {
                    if (part !in kept) throw AssertionError("Too much was left out: $part in $kept")
                }

                // What ended the app and its host: the next start sends it before anyone is signed in.
                val next = nextStart(dir)
                File.Copy(Path.Combine(dir, "profiles.json"), Path.Combine(next, "profiles.json"))
                reporting(next, NEVER) { it.crashed(IllegalStateException(text)) }
                val crash = "1\nInvalidOperationException\n$text\nat Quay.Host.Program.Main() in /home/$name/x.cs:line 1"
                File.WriteAllText(Path.Combine(project(next), "host.crash"), crash)
                val after = nextStart(next)
                File.Copy(Path.Combine(next, "profiles.json"), Path.Combine(after, "profiles.json"))
                reporting(after, NEVER) { until("both arrive") { sentry.Items("event").size == 4 } }
                expectNoName(sentry, name, "of the next start")
            }
        }
    }
    test("an error doesn't read the names of the profiles from storage, but knows them") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, NEVER, tv) { untilInUse(dir) }
            }
            val next = nextStart(dir)
            val file = Path.Combine(next, "profiles.json")
            File.WriteAllText(file, SavedProfiles(listOf(SavedProfile("https://quay.example", "1", "Zora Other", "token"))).encode())
            reporting(next) { telemetry ->
                Telemetry.distribution("playback.startup", 250.0, Telemetry.MILLISECONDS)
                until("the reports are under way") { sentry.Items("trace_metric").size == 1 }
                File.Delete(file)
                telemetry.failed(IllegalStateException("kept before Zora Other"), how = "background")
                until("it arrives") { sentry.Items("event").size == 1 }
                val all: String = sentry.All
                if ("Zora" in all || "kept before [profile]" !in all) throw AssertionError("Not as it should be: $all")
            }
        }
    }
    test("a Sentry that refuses connections gets the reports once it is back") { dir ->
        withSentry { server, unused ->
            val gone = FakeSentry(0)
            gone.Dispose()
            server.SentryDsn = gone.Dsn
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    val start = TimeSource.Monotonic.markNow()
                    telemetry.failed(lost(), how = "background")
                    Telemetry.problem("kind", "title")
                    if (start.elapsedNow() > 1000.milliseconds) throw AssertionError("The caller waited for ${start.elapsedNow()}")
                    until("both are kept") { waiting(dir) == 2 }
                    delay(500.milliseconds)
                    assertEquals(2, waiting(dir), "reports after some tries")
                    val back = FakeSentry(gone.Port)
                    try {
                        until("both arrive") { back.Items("event").size == 2 }
                        until("nothing waits any more") { waiting(dir) == 0 }
                    } finally {
                        back.Dispose()
                    }
                }
            }
            assertEquals(0, unused.Requests, "what the other Sentry got")
        }
    }
    test("an error that nothing catches ends the program, and is sent by the next start") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, NEVER, tv) { untilInUse(dir) }
            }
            val next = nextStart(dir)
            assertEquals(false, FakeSentry.RunAgain("crash", next), "the program ended by itself")
            assertEquals(1, files(next, "*.fatal").size, "errors that ended the app")
            reporting(next, NEVER) {
                until("it arrives") { sentry.Items("event").size == 1 }
                val event = sentry.item("event")
                assertEquals("fatal", event.at("level"))
                val error = event.getValue("exception").jsonObject.getValue("values").jsonArray.single().jsonObject
                assertEquals("nobody catches this", error.at("value"))
                assertEquals("false", error.at("mechanism", "handled"))
            }
        }
    }
}

/** What "an error that nothing catches" runs in a process of its own: the app with its data in [dir], until such an error ends it. */
internal fun endByError(dir: String) {
    val telemetry = TizenTelemetry(dir, "0.4.0", CoroutineScope(SupervisorJob() + Dispatchers.Default), NEVER)
    telemetry.startSaved()
    FakeSentry.EndByError(telemetry::crashed)
}

/** Holds the report that it is in up until [goOn]. */
private class Late {
    private val asked = ManualResetEvent(false)
    private val go = ManualResetEvent(false)

    suspend fun untilAsked() = until("the report is being written") { asked.WaitOne(0) }

    fun goOn() {
        go.Set()
    }

    override fun toString(): String {
        asked.Set()
        go.WaitOne()
        return "late"
    }
}

private class Unprintable {
    override fun toString(): String = error("This can't be printed")

    class Error : RuntimeException() {
        override val message: String get() = error("This has no message")
    }
}

/** One of three kinds of errors. */
private fun of(kind: Int, cause: Throwable?): Throwable = when (kind) {
    0 -> IllegalStateException("state", cause)
    1 -> IllegalArgumentException("argument", cause)
    else -> UnsupportedOperationException("operation", cause)
}

private fun aFunctionWithANameThatIsLongEnoughToFillAReportWithItsCallsSoonerThanMostWould(depth: Int, cause: Throwable?): Int {
    if (depth == 0) throw IllegalStateException("deep", cause)
    return 1 + aFunctionWithANameThatIsLongEnoughToFillAReportWithItsCallsSoonerThanMostWould(depth - 1, cause)
}
