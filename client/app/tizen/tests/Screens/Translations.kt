import Quay.FakeServer.FakeQuay
import Quay.FakeServer.FakeSchmaeh
import System.IO.Directory
import io.github.bierdav.schmaeh.Catalog
import io.github.bierdav.schmaeh.Layer
import io.github.bierdav.schmaeh.Translations
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import quay.ui.i18n.generated.SchmaehCatalog

/** Nobody answers there: the tests must not ask the real Schmäh. */
internal const val NO_SCHMAEH = "http://127.0.0.1:1"

private const val ENGLISH = "Server address"
private const val GERMAN = "Adresse des Servers"

/** How long the app may show English although it has kept the German: far less than [SLOW_MS]. */
private const val AT_ONCE_MS = 2000
private const val SLOW_MS = 3500

/** Quay's texts from Schmäh: what the build's catalogue is, and the page that asks for the server in German. */
internal fun translations(pictures: String, quay: FakeQuay) {
    val data = Directory.CreateTempSubdirectory("quay-translations").FullName
    val schmaeh = FakeSchmaeh(SchmaehCatalog.PROJECT, SchmaehCatalog.CHANNEL, SchmaehCatalog.DIGEST)
    schmaeh.Publish("de", "sign_in_server", GERMAN)
    schmaeh.Publish("de", "sign_in_title", "Bei Quay anmelden")
    val app = TranslatedApp(data, pictures, schmaeh.Url)

    screen("translations: the catalogue has the digest that Gradle computed") {
        expect(SchmaehCatalog.DIGEST, Catalog.parse(SchmaehCatalog.JSON).digest, "digest")
    }
    screen("translations: a number in a text") {
        val german = Layer("de", mapOf("title_season" to "Staffel {arg1}"))
        val texts = Translations("de-AT", Catalog.parse(SchmaehCatalog.JSON), listOf(german))
        expect("Staffel 12", texts.formatOrNull("title_season", mapOf("arg1" to 12)), "text")
    }
    screen("translations: a language chosen while the app runs shows, and English again") {
        app.run { tv ->
            tv.waitForText(ENGLISH)
            tv.language.select("de")
            tv.waitForText(GERMAN)
            tv.waitForNo(ENGLISH)
            tv.picture("t1-german")
            tv.language.select("en")
            tv.waitForText(ENGLISH)
            tv.waitForNo(GERMAN)
            tv.language.select("de")
            tv.waitForText(GERMAN)
            tv.frames(20) // until the choice is on the disk
        }
    }
    screen("translations: after a restart the kept ones show at once, although the server takes its time") {
        schmaeh.DelayMs = SLOW_MS
        app.run { tv -> tv.isGermanAtOnce() }
        schmaeh.DelayMs = 0
    }
    screen("translations: they show without the server") {
        schmaeh.Away = true
        app.run { tv -> tv.isGermanAtOnce() }
        schmaeh.Away = false
    }
    screen("translations: a server that was away is asked again, and what is new shows without a restart") {
        schmaeh.Away = true
        app.run { tv ->
            tv.waitForText(GERMAN)
            schmaeh.Publish("de", "sign_in_server", "Neue Adresse")
            schmaeh.Away = false
            tv.waitForText("Neue Adresse")
            schmaeh.Publish("de", "sign_in_server", GERMAN)
            tv.waitForText(GERMAN)
        }
    }
    screen("translations: Austrian falls back on German, and what is missing or doesn't fit on English") {
        schmaeh.Publish("de-AT", "sign_in_title", "Servus bei Quay")
        schmaeh.Publish("de-AT", "no_such_text", "Gibt es nicht")
        schmaeh.Publish("de-AT", "sign_in_continue", "Weiter mit {{name}}")
        app.run { tv ->
            tv.language.select("de-AT")
            tv.waitForText("Servus bei Quay")
            tv.waitForText(GERMAN)
            tv.waitForText("Connect to your Quay server") // nobody has translated it
            tv.waitForText("Continue to sign in") // its translation wants something that the app doesn't give
        }
    }
    screen("translations: a text with something in it") {
        val signingIn = Directory.CreateTempSubdirectory("quay-translations-code").FullName
        schmaeh.Publish("de", "tv_pair_step_open", "Am Handy {arg1} öffnen")
        withTv(quay.Url, signingIn, pictures, schmaeh = schmaeh.Url) { tv ->
            tv.language.select("de")
            tv.waitForText("Am Handy quay.example.test/pair öffnen")
            tv.picture("t2-german-code")
        }
    }
    screen("translations: a catalogue that Schmäh doesn't know leaves all in English") {
        val unknown = FakeSchmaeh(SchmaehCatalog.PROJECT, SchmaehCatalog.CHANNEL, "0".repeat(SchmaehCatalog.DIGEST.length))
        unknown.Publish("de", "sign_in_server", GERMAN)
        withTv("", Directory.CreateTempSubdirectory("quay-translations-unknown").FullName, pictures, schmaeh = unknown.Url) { tv ->
            tv.language.select("de")
            tv.waitFor("question to Schmäh") { unknown.Requests.any { it.endsWith("release.json 404") } }
            tv.frames(20)
            tv.waitForText(ENGLISH)
        }
        unknown.Dispose()
    }
    schmaeh.Dispose()
}

/** The app on a TV that keeps its files in [data] from one run to the next, at the page that asks for the server. */
private class TranslatedApp(private val data: String, private val pictures: String, private val schmaeh: String) {
    fun run(body: (Tv) -> Unit) = withTv("", data, pictures, schmaeh = schmaeh, body = body)
}

private fun Tv.isGermanAtOnce() {
    val start = TimeSource.Monotonic.markNow()
    waitForText(GERMAN)
    val took = start.elapsedNow()
    println("      German after ${took.inWholeMilliseconds} ms")
    check(took < AT_ONCE_MS.milliseconds) { "German only after $took" }
}
