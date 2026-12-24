import Quay.FakeServer.FakeSentry
import System.DateTimeOffset
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import quay.tizen.telemetry.ScreenRecording
import kotlin.time.Duration.Companion.milliseconds

private const val WIDTH = 4
private const val HEIGHT = 2

/** What draws takes a picture with nothing but [color] in it, and it is made small. */
private suspend fun ScreenRecording.show(color: Int, heldUpMs: Double = 1.0) {
    begin()
    val pixels = checkNotNull(buffer(WIDTH * HEIGHT * 4)) { "The last picture is still in use" }
    pixels.fill(color.toByte())
    taken(WIDTH, HEIGHT, agoMs = 0, heldUpMs)
    until("the picture is made small") { buffer(WIDTH * HEIGHT * 4) != null }
}

/** Longer than a recording goes on after the last key. */
private suspend fun until(what: String, condition: () -> Boolean) {
    repeat(500) {
        if (condition()) return
        delay(20.milliseconds)
    }
    throw AssertionError("Not after 10 seconds: $what")
}

private fun FakeSentry.colors(): List<Int> = Pictures().map { it.Webp[0].toInt() }

internal fun replayTests() {
    test("pictures of the pages become a replay of whoever is signed in, and reports name it") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                val name = tv.signInByPhone().name
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    val screen = telemetry.screen
                    val before = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
                    screen.pagesShown(ALICE)
                    assertEquals(true, screen.isOn(), "recording")
                    screen.show(1)
                    // The same again, which needs no picture.
                    screen.show(1)
                    screen.show(2)
                    telemetry.failed(lost(), how = "background")
                    // Five seconds after the last key, which is asked with every frame.
                    until("the replay arrives") { !screen.isOn() && sentry.Pictures().size == 2 }
                    assertEquals(listOf(1, 2), sentry.colors())
                    if (sentry.Pictures()[0].Time !in before..DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()) throw AssertionError("A wrong time")

                    val replay = sentry.item("replay_event")
                    assertEquals(ALICE, replay.at("user", "id"))
                    assertEquals(setOf("id"), replay.getValue("user").jsonObject.keys, "what is said about the user")
                    assertEquals("quay-tv@0.4.0", replay.at("release"))
                    assertEquals("test", replay.at("environment"))
                    assertEquals("Wohnzimmer Ä", replay.at("contexts", "device", "name"))
                    assertEquals("QE55S90D", replay.at("contexts", "device", "model"))
                    assertEquals("0", replay.at("segment_id"))
                    assertEquals("never", replay.at("sdk", "settings", "infer_ip"), "whether Sentry adds the sender's address")
                    until("the error arrives") { sentry.Items("event").size == 1 }
                    assertEquals(replay.at("replay_id"), sentry.item("event").at("contexts", "replay", "replay_id"))

                    // The same replay goes on with the next key.
                    screen.used()
                    screen.show(3)
                    until("its second piece arrives") { !screen.isOn() && sentry.Pictures().size == 3 }
                    assertEquals(replay.at("replay_id"), sentry.item("replay_event", 1).at("replay_id"))
                    assertEquals("1", sentry.item("replay_event", 1).at("segment_id"))
                    assertEquals(0, waiting(dir), "files")
                }
                expectNoName(sentry, name, "with a replay")
            }
        }
    }
    test("a picture that is ready only after the recording has ended still arrives, and so does all when the app is hidden") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    val screen = telemetry.screen
                    screen.pagesShown(ALICE)
                    screen.begin()
                    until("the recording ends") { !screen.isOn() }
                    checkNotNull(screen.buffer(WIDTH * HEIGHT * 4)).fill(1)
                    screen.taken(WIDTH, HEIGHT, agoMs = 5_000, heldUpMs = 1.0)
                    // Nobody asks whether to record.
                    until("the late one arrives") { sentry.Pictures().size == 1 }

                    screen.used()
                    screen.show(2)
                    screen.hidden()
                    until("the one before the app was hidden arrives") { sentry.Pictures().size == 2 }
                    assertEquals(listOf(1, 2), sentry.colors())
                }
            }
        }
    }
    test("nothing is recorded on the screens that sign in") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    val screen = telemetry.screen
                    screen.used()
                    assertEquals(false, screen.isOn(), "recording before the pages show")
                    screen.pagesShown(ALICE)
                    assertEquals(true, screen.isOn(), "recording the pages")
                    screen.show(1)
                    screen.pagesShown(null)
                    screen.used()
                    assertEquals(false, screen.isOn(), "recording after they are gone")
                    until("what was recorded arrives all the same") { !screen.isOn() && sentry.Pictures().size == 1 }
                }
            }
        }
    }
    test("another profile's replay is another one") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    val screen = telemetry.screen
                    screen.pagesShown(ALICE)
                    screen.show(1)
                    // One is on its way when Alice's pages go.
                    screen.begin()
                    assertEquals(true, screen.isExpected(), "the picture on its way")
                    tv.auth.addProfile()
                    server.AnswerNextPoll("approved-bob")
                    tv.signInByPhone()
                    until("the first one's replay arrives") { sentry.Pictures().size == 1 }
                    until("it isn't wanted any more") { !screen.isExpected() }
                    checkNotNull(screen.buffer(WIDTH * HEIGHT * 4)).fill(3)
                    screen.taken(WIDTH, HEIGHT, agoMs = 0, heldUpMs = 1.0)
                    // The screen still shows Alice's.
                    screen.used()
                    delay(200.milliseconds)
                    assertEquals(false, screen.isOn(), "recording Alice's pages for Bob")
                    screen.pagesShown(BOB)
                    until("Bob is signed in") { screen.isOn() }
                    screen.show(2)
                    until("the second one's replay arrives") { !screen.isOn() && sentry.Pictures().size == 2 }
                    assertEquals(listOf(1, 2), sentry.colors())
                    val replays = listOf(sentry.item("replay_event", 0), sentry.item("replay_event", 1))
                    assertEquals(listOf<String?>(ALICE, BOB), replays.map { it.at("user", "id") })
                    assertEquals(2, replays.map { it.at("replay_id") }.distinct().size, "replays")
                    assertEquals(listOf<String?>("0", "0"), replays.map { it.at("segment_id") })
                }
            }
        }
    }
    test("a server that wants no replays gets all other reports") { dir ->
        withSentry { server, sentry ->
            server.NoReplays = true
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    telemetry.screen.pagesShown(ALICE)
                    assertEquals(false, telemetry.screen.isOn(), "recording")
                    assertEquals(null, telemetry.screen.buffer(4), "room for a picture")
                    telemetry.failed(lost(), how = "background")
                    until("the error arrives") { sentry.Items("event").size == 1 }
                    assertEquals("QE55S90D", sentry.item("event").at("contexts", "device", "model"))
                }
            }
        }
    }
    test("a TV that pictures hold up takes no more of them, and says so") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    val screen = telemetry.screen
                    screen.pagesShown(ALICE)
                    // Not in a row, and then so.
                    for ((color, ms) in listOf(40.0, 16.0, 2.0, 16.0, 17.0).withIndex()) screen.show(color, ms)
                    assertEquals(true, screen.isOn(), "recording")
                    screen.show(5, 18.0)
                    screen.used()
                    assertEquals(false, screen.isOn(), "recording")
                    until("it says so") { sentry.Items("trace_metric").size == 1 }
                    val metric = sentry.item("trace_metric").getValue("items").jsonArray.single().jsonObject
                    assertEquals("replay.capture", metric.at("name"))
                    assertEquals(40.0, metric.at("value")?.toDouble())
                    assertEquals(JsonPrimitive(true), metric.getValue("attributes").jsonObject.getValue("stopped").jsonObject["value"])
                    until("what it has arrives") { sentry.Pictures().size == 5 }
                }
            }
        }
    }
    test("after some pictures the TV says once how long they took") { dir ->
        withSentry { server, sentry ->
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    telemetry.screen.pagesShown(ALICE)
                    for (color in 1..25) telemetry.screen.show(color, if (color == 7) 6.0 else 3.0)
                    until("it says so") { sentry.Items("trace_metric").size == 1 }
                    delay(200.milliseconds)
                    assertEquals(1, sentry.Items("trace_metric").size, "times it says so")
                    val metric = sentry.item("trace_metric").getValue("items").jsonArray.single().jsonObject
                    assertEquals(6.0, metric.at("value")?.toDouble())
                    assertEquals("20", metric.at("attributes", "pictures", "value"))
                    assertEquals(JsonPrimitive(false), metric.getValue("attributes").jsonObject.getValue("stopped").jsonObject["value"])
                }
            }
        }
    }
    test("a replay that Sentry doesn't take is sent again, and never waits in a file") { dir ->
        withSentry { server, sentry ->
            sentry.Status = 503
            withTv(server, dir) { tv ->
                tv.auth.start()
                tv.signInByPhone()
                reporting(dir, tv = tv) { telemetry ->
                    untilInUse(dir)
                    telemetry.screen.pagesShown(ALICE)
                    telemetry.screen.show(1)
                    until("Sentry is asked") { !telemetry.screen.isOn() && sentry.Requests >= 1 }
                    assertEquals(0, waiting(dir), "files")
                    sentry.Status = 200
                    until("the replay arrives") { sentry.Pictures().size == 1 }
                }
            }
        }
    }
}
