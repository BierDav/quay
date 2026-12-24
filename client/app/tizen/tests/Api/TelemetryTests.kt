import Quay.FakeServer.FakeQuay
import Quay.FakeServer.FakeSentry
import System.IO.Directory
import System.IO.File
import System.IO.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import quay.telemetry.Telemetry
import quay.tizen.telemetry.SendTimes
import quay.tizen.telemetry.TizenTelemetry
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

private val AT_ONCE = SendTimes(first = 0.milliseconds, again = 200.milliseconds)
private val NEVER = SendTimes(first = 60.minutes)

/** One run of the app: its reports, with whoever [tv] signs in. */
private suspend fun reporting(dir: String, times: SendTimes = AT_ONCE, tv: Tv? = null, body: suspend (TizenTelemetry) -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val telemetry = TizenTelemetry(dir, "0.4.0", scope, times)
    try {
        telemetry.startSaved()
        if (tv != null) scope.launch { telemetry.follow(tv.auth.state) }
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
private suspend fun untilInUse(dir: String) = until("the server's Sentry is in use") {
    Directory.Exists(folder(dir)) && File.Exists(Path.Combine(dir, "telemetry.json"))
}

private fun waiting(dir: String): Int = if (Directory.Exists(folder(dir))) Directory.GetFiles(folder(dir)).size else 0

private fun FakeSentry.item(type: String, number: Int = 0): JsonObject = Json.parseToJsonElement(Items(type)[number]).jsonObject

private fun JsonObject.at(vararg path: String): String? {
    var next: JsonObject = this
    for (name in path.dropLast(1)) next = next[name]?.jsonObject ?: return null
    return (next[path.last()] as? JsonPrimitive)?.content
}

private suspend fun withSentry(body: suspend (FakeQuay, FakeSentry) -> Unit) = withQuay { quay ->
    val sentry = FakeSentry()
    try {
        quay.server.SentryDsn = sentry.Dsn
        body(quay.server, sentry)
        assertEquals(null, sentry.Problem, "what Sentry says")
    } finally {
        Telemetry.use(null)
        sentry.Dispose()
    }
}

private fun lost(): Throwable = try {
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
    test("playback and errors are reported, with the profile and without secrets") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                val name = tv.signInByPhone().name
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
                    assertEquals(name, failure.at("user", "username"))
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
            // The reporter of the run before is still in this process and takes its folder along when the next one starts.
            val next = Directory.CreateDirectory(Path.Combine(dir, "next")).FullName
            Directory.Move(folder(dir), folder(next))
            File.Move(Path.Combine(dir, "telemetry.json"), Path.Combine(next, "telemetry.json"))
            FakeSentry.CrashHost(next)
            val asked = server.RequestCount("getClientConfig")
            reporting(next) {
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
        Directory.CreateDirectory(folder(dir))
        FakeSentry.CrashHost(dir)
        reporting(dir) { assertEquals(false, Directory.Exists(folder(dir)), "the folder for reports") }
    }
    test("reports end with the server's Sentry") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, NEVER, tv) { telemetry ->
                    untilInUse(dir)
                    telemetry.failed(lost(), how = "background")
                }
                server.SentryDsn = null
                reporting(dir, NEVER, tv) {
                    until("what waited is gone") { !Directory.Exists(folder(dir)) }
                    until("the Sentry is forgotten") { !File.Exists(Path.Combine(dir, "telemetry.json")) }
                }
                assertEquals(0, sentry.Requests, "what the Sentry got")
            }
        }
    }
}
