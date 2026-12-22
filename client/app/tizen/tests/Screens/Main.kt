import Quay.FakeServer.FakeQuay
import Quay.FakeSync.FakeSync
import System.IO.Directory
import System.IO.File
import System.IO.Path
import System.Threading.Monitor
import System.Threading.Thread
import androidx.compose.ui.host.ClrComposeHost
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.ImageResult
import coil3.svg.SvgDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.jetbrains.skia.impl.NativeReleaseQueue
import quay.data.di.ActiveProfileHost
import quay.data.sync.QuayConnectionFactory
import quay.tizen.FileUiStateStorage
import quay.tizen.QuayTizenApp
import quay.tizen.QuayTizenRemote
import quay.tizen.installImageLoader
import quay.tizen.auth.ProfileStore
import quay.tizen.auth.ServerAddress
import quay.tizen.auth.TizenAuth
import quay.tizen.auth.TizenAuthState

private const val WIDTH = 1920
private const val HEIGHT = 1080
private const val FRAME_MS = 16
private val RAIL = listOf("Home", "Search", "Account")
private const val PATIENCE_MS = 10_000

/** What was posted to the thread that draws. */
private class Work {
    private val blocks = ArrayDeque<() -> Unit>()

    fun post(block: () -> Unit) {
        Monitor.Enter(blocks)
        try {
            blocks.addLast(block)
        } finally {
            Monitor.Exit(blocks)
        }
    }

    private fun next(): (() -> Unit)? {
        Monitor.Enter(blocks)
        try {
            return blocks.removeFirstOrNull()
        } finally {
            Monitor.Exit(blocks)
        }
    }

    fun run() {
        while (true) {
            val block = next() ?: return
            block()
        }
    }
}

/** Knows every window's semantics, to read what is on the screen. */
private class Platform : PlatformContext.Empty() {
    val owners = ArrayList<SemanticsOwner>()

    override val semanticsOwnerListener: PlatformContext.SemanticsOwnerListener =
        object : PlatformContext.SemanticsOwnerListener {
            override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) {
                owners.add(semanticsOwner)
            }

            override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) {
                owners.remove(semanticsOwner)
            }

            override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit

            override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
        }
}

/** One run of the app on a TV whose data folder is [dir], built with the address [builtIn]. */
private class Tv(builtIn: String, dir: String, private val pictures: String) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val profiles = ActiveProfileHost()
    private val work = Work()
    private val platform = Platform()
    private val surface = Surface.makeRasterN32Premul(WIDTH, HEIGHT)
    private var time = 0L
    var left = false

    val opened = ArrayList<String>()
    val auth = TizenAuth(profiles, QuayConnectionFactory(dir), ProfileStore(dir), ServerAddress(dir, builtIn), "Wohnzimmer")
    private val tizen = QuayTizenRemote({ left = true }, { opened.add(it) })
    private val host = ClrComposeHost({ work.post(it) }, WIDTH, HEIGHT, 1f, platform)

    init {
        host.setContent { QuayTizenApp(tizen, auth, FileUiStateStorage(dir), scope) }
    }

    fun frames(count: Int) {
        for (i in 1..count) {
            work.run()
            time += FRAME_MS * 1_000_000L
            surface.canvas.clear(0)
            host.render(surface.canvas, time)
            Thread.Sleep(FRAME_MS)
        }
    }

    private fun nodes(): List<SemanticsNode> {
        val found = ArrayList<SemanticsNode>()
        fun add(node: SemanticsNode) {
            found.add(node)
            for (child in node.children) add(child)
        }
        for (owner in platform.owners.toList()) add(owner.unmergedRootSemanticsNode)
        return found
    }

    fun texts(): List<String> {
        val texts = ArrayList<String>()
        for (node in nodes()) {
            for (text in node.config.getOrNull(SemanticsProperties.Text) ?: emptyList()) texts.add(text.text)
            val typed = node.config.getOrNull(SemanticsProperties.EditableText)
            if (typed != null) texts.add("[" + typed.text + "]")
        }
        return texts
    }

    /** The texts of the element the remote is on, and the names of its icons. */
    fun focused(): String {
        val node = nodes().lastOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true } ?: return "nothing"
        val texts = ArrayList<String>()
        fun add(part: SemanticsNode) {
            for (text in part.config.getOrNull(SemanticsProperties.Text) ?: emptyList()) texts.add(text.text)
            for (icon in part.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()) texts.add(icon)
            val typed = part.config.getOrNull(SemanticsProperties.EditableText)
            if (typed != null) texts.add("[" + typed.text + "]")
            for (child in part.children) add(child)
        }
        add(node)
        return texts.joinToString(" ")
    }

    fun waitFor(what: String, met: () -> Boolean) {
        var waited = 0
        while (!met()) {
            if (waited > PATIENCE_MS) throw IllegalStateException("No $what. On the screen: ${texts()}, focus on ${focused()}")
            frames(1)
            waited += FRAME_MS
        }
    }

    fun waitForText(text: String) = waitFor("\"$text\"") { texts().any { text in it } }

    fun press(key: Key, codePoint: Int = 0) {
        host.sendKey(key.keyCode, down = true, codePoint = codePoint)
        host.sendKey(key.keyCode, down = false, codePoint = codePoint)
        frames(12)
    }

    /** Presses [keys] in turn until the remote is on the element with [text]: where it starts depends on how fast the code came. */
    fun goTo(text: String, keys: List<Key>) {
        val way = ArrayList<String>()
        way.add(focused())
        for (i in 0..17) {
            if (text in way.last()) return
            press(keys[i % keys.size])
            way.add(focused())
        }
        check(text in way.last()) { "The remote doesn't reach \"$text\". It went: $way" }
    }

    /**
     * Opens a page from the rail, whatever has the focus. It comes from another page: opening the one that shows leaves the focus
     * on the rail, and from there Right doesn't lead into Home, because its first picture runs under the rail (on the JVM too).
     */
    fun open(page: String) {
        press(if (page == "Account") "Home" else "Account")
        press(page)
    }

    private fun press(page: String) {
        // In the search field, Left only moves the cursor.
        for (i in 0..11) if (focused() !in RAIL) press(if (focused().startsWith("[")) Key.DirectionDown else Key.DirectionLeft)
        for (i in RAIL) press(Key.DirectionUp)
        goTo(page, listOf(Key.DirectionDown))
        press(Key.Enter)
        frames(40) // until the page has taken the focus
    }

    fun type(text: String) {
        for (char in text) {
            host.sendKey(char.uppercaseChar().code.toLong(), down = true, codePoint = char.code)
            host.sendKey(char.uppercaseChar().code.toLong(), down = false, codePoint = char.code)
            frames(2)
        }
    }

    fun back() {
        tizen.onKey("XF86Back")
        frames(30)
    }

    fun picture(name: String) {
        frames(80) // the focus ring looks twice a second where to go
        val png = checkNotNull(surface.makeImageSnapshot().encodeToData()).bytes
        File.WriteAllBytes(Path.Combine(pictures, "$name.png"), UByteArray(png.size) { png[it].toUByte() })
        println("      $name: ${texts()}, focus on ${focused()}")
    }

    fun close() {
        host.close()
        scope.cancel()
        // Or its profile's sync goes on, and the next run's waits for it.
        runBlocking { profiles.close() }
    }
}

private var failed = 0

private fun screen(name: String, body: () -> Unit) {
    try {
        body()
        println("ok    $name")
    } catch (
        @Suppress("TooGenericExceptionCaught") e: Throwable,
    ) {
        failed++
        println("FAIL  $name: $e")
        println(e.stackTraceToString().lines().drop(1).take(25).joinToString("\n"))
    }
}

private fun withTv(builtIn: String, dir: String, pictures: String, body: (Tv) -> Unit) {
    val tv = Tv(builtIn, dir, pictures)
    try {
        body(tv)
    } finally {
        tv.close()
    }
}

private fun expect(expected: Any?, actual: Any?, what: String) =
    check(expected == actual) { "$what: expected $expected, was $actual" }

/** A page of Quay, reached with the remote from the rail. When something is missing, the picture shows what was there. */
private fun page(tv: Tv, name: String, rail: String?, body: () -> Unit) = screen(name) {
    try {
        if (rail != null) tv.open(rail)
        body()
    } catch (
        @Suppress("TooGenericExceptionCaught") e: Throwable,
    ) {
        tv.picture("failed-" + name.replace(" ", "-"))
        throw e
    }
}

/** Quay's pages, one after the other in the same run. */
@Suppress("LongMethod") // One page after the other.
private fun pages(tv: Tv, sync: FakeSync) {
    val down = listOf(Key.DirectionDown)
    page(tv, "Home opens for the profile", null) {
        tv.waitForText("Bob")
        tv.goTo("Bob", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("Start watching")
        tv.picture("8-home")
    }
    page(tv, "Home fills from the sync, and shows the feed", "Home") {
        check("Harbour" !in tv.texts()) { "the library is there before its sync: ${tv.texts()}" }
        fillLibrary(sync)
        tv.waitForText("2 h 16 min") // the film's length, beside the first picture; all else came before it
        tv.goTo("Harbour", down)
        tv.picture("9-home-library")
        tv.goTo("Film", down)
        tv.waitForText("Im Trend")
        tv.picture("10-home-feed")
    }
    page(tv, "a film opens from Home, its video too, and Back returns", "Home") {
        tv.goTo("More", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("A hacker learns the truth.")
        tv.waitFor("focus on Watch now") { "Watch now" in tv.focused() }
        tv.picture("11-film")
        tv.press(Key.Enter)
        tv.waitForText("It can't play films and series yet.")
        tv.picture("12-player-missing")
        expect("Back", tv.focused(), "the player has the focus")
        tv.back()
        tv.waitForText("A hacker learns the truth.")
        // Not "Watch now", where it was: Quay's own code puts it on the rail when the player closes over a page (on the JVM too).
        expect("Home", tv.focused(), "the app has the focus again")
        tv.back()
        tv.waitForText("Start watching")
        expect(false, tv.left, "left the app")
    }
    page(tv, "a series opens with its episodes", "Home") {
        tv.goTo("Harbour", down)
        tv.press(Key.Enter)
        tv.waitForText("Low tide")
        tv.picture("13-series")
        tv.goTo("High tide", down)
        tv.goTo("Low tide", listOf(Key.DirectionRight))
        tv.picture("14-episodes")
        tv.back()
    }
    page(tv, "Search finds something", "Search") {
        tv.waitForText("Trending now")
        tv.picture("15-search")
        tv.goTo("[]", listOf(Key.DirectionRight, Key.DirectionUp))
        tv.type("matrix")
        tv.waitForText("Results")
        tv.picture("16-results")
    }
    page(tv, "Account and Settings open", "Account") {
        tv.waitForText("Alice Ö.")
        tv.picture("17-account")
        tv.goTo("Settings", listOf(Key.DirectionRight, Key.DirectionUp))
        tv.press(Key.Enter)
        tv.waitForText("The profile with the star opens")
        tv.picture("18-settings")
        tv.back()
        tv.waitForText("Who’s watching?")
    }
    page(tv, "a row of the feed opens as a page", "Home") {
        tv.goTo("Im Trend", down)
        tv.press(Key.Enter)
        tv.waitFor("focus on Back") { tv.focused() == "Back" }
        tv.picture("19-category")
        tv.back()
        tv.goTo("Im Trend", down)
    }
}

/** What an admin adds and Bob watches elsewhere, while the TV shows Home: a film, and a series. All of it comes through the sync. */
private fun fillLibrary(sync: FakeSync) {
    val times = """"created_at":"2026-12-13 04:00:00+00","updated_at":"2026-12-13 04:00:00+00""""
    // A text in several languages is JSON inside the row's JSON.
    fun text(english: String) = """"{\"en\":\"$english\"}""""
    fun title(id: String, kind: String, tmdb: Int, name: String, overview: String) = sync.Put(
        "library",
        "titles",
        id,
        """{"kind":"$kind","tmdb_id":$tmdb,"original_title":"$name","name":${text(name)},"overview":${text(overview)},"original_language":"en",""" +
            """"tagline":"{}","genres":"[{\"en\":\"Drama\"}]","year":2026,"runtime_minutes":136,"poster":${text("/$kind.png")},""" +
            """"backdrop":"/$kind.png","logo":"{}","fetched_at":"2026-12-13 04:00:00+00","added_at":"2026-12-13 04:00:00+00",$times}""",
    )
    fun video(id: String, title: String, episode: String) = sync.Put(
        "library",
        "videos",
        id,
        """{"title_id":"$title","episode_id":$episode,"state":"ready","size_bytes":1,"audio":"[]","subtitles":"[]",$times}""",
    )
    val film = "01950000-0000-7000-8000-000000000101"
    val series = "01950000-0000-7000-8000-000000000102"
    title(series, "show", 1399, "Harbour", "A town by the sea.")
    video("01950000-0000-7000-8000-000000000201", film, "null")
    sync.Put("library", "seasons", "s1", """{"title_id":"$series","number":1,"name":${text("Season 1")},"overview":"{}",$times}""")
    for ((number, name) in listOf(1 to "High tide", 2 to "Low tide", 3 to "Ebb")) {
        sync.Put(
            "library",
            "episodes",
            "e$number",
            """{"season_id":"s1","title_id":"$series","number":$number,"name":${text(name)},"overview":"{}","runtime_minutes":45,$times}""",
        )
        video("v$number", series, "\"e$number\"")
    }
    sync.Put(
        "profile:bob",
        "progress",
        "p1",
        """{"profile_id":"01950000-0000-7000-8000-000000000002","title_id":"$series","episode_id":"e2","position_seconds":900,""" +
            """"duration_seconds":2700,"watched":0,$times}""",
    )
    // Last: Home shows its length without scrolling, so the test knows that all of it has come.
    title(film, "movie", 603, "The Matrix", "A hacker learns the truth.")
}

/** Artwork comes from [server] instead of TMDB, which the tests must never ask. The parts are those of TizenImages.kt. */
private fun artworkFrom(server: String) {
    val redirect = object : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val url = chain.request.data.toString()
            if (!url.startsWith("https://image.tmdb.org/")) return chain.proceed()
            val request = chain.request.newBuilder().data(server + "/" + url.substringAfterLast('/')).build()
            return chain.withRequest(request).proceed()
        }
    }
    val loader = ImageLoader.Builder(coil3.PlatformContext.INSTANCE).components {
        // First: the loader's own last step doesn't go on to what is added after it.
        add(redirect)
        add(KtorNetworkFetcherFactory())
        add(SvgDecoder.Factory())
    }
    SingletonImageLoader.setUnsafe(loader.build())
}

/** Red, green and blue from left to right, darker towards the bottom: shows a swapped colour or a stretched picture. */
private fun testPicture(): UByteArray {
    val surface = Surface.makeRasterN32Premul(600, 900)
    val paint = Paint()
    for ((column, color) in listOf(0xE05040, 0x40A060, 0x4060D0).withIndex()) {
        for (row in 0..8) {
            val light = 100 - row * 8
            val part = { shift: Int -> ((color shr shift) and 0xFF) * light / 100 }
            paint.color = (0xFF shl 24) or (part(16) shl 16) or (part(8) shl 8) or part(0)
            surface.canvas.drawRect(Rect.makeXYWH(column * 200f, row * 100f, 200f, 100f), paint)
        }
    }
    paint.color = -1
    surface.canvas.drawCircle(300f, 450f, 150f, paint)
    val png = checkNotNull(surface.makeImageSnapshot().encodeToData()).bytes
    return UByteArray(png.size) { png[it].toUByte() }
}

fun main(args: Array<String>) {
    val pictures = args[0]
    val base = System.AppContext.BaseDirectory
    val server = FakeQuay(Path.Combine(base, "responses"), Path.Combine(pictures, "requests.jsonl"))
    val sync = FakeSync()
    server.Sync = sync
    server.OtherPolls = "pending"
    val typing = Directory.CreateTempSubdirectory("quay-typing").FullName
    val data = Directory.CreateTempSubdirectory("quay-screens").FullName

    screen("the image loader is set up") {
        installImageLoader(Path.Combine(data, "images"))
        expect(1000L, NativeReleaseQueue.minPixelCollectIntervalMillis, "least time between collections for bitmaps")
    }
    screen("without an address the app asks for one, and Back leaves it") {
        withTv("", typing, pictures) { tv ->
            tv.waitForText("Server address")
            tv.picture("1-address")
            tv.back()
            expect(true, tv.left, "left the app")
        }
    }
    screen("the remote reaches the address field, and a typed address is used") {
        withTv("", typing, pictures) { tv ->
            tv.waitForText("Server address")
            tv.goTo("[]", listOf(Key.DirectionUp))
            tv.type("https://127.0.0.1:1")
            tv.picture("2-typed")
            check("[https://127.0.0.1:1]" in tv.texts()) { "typed: ${tv.texts()}" }
            tv.press(Key.Enter)
            tv.waitFor("code for the address") { (tv.auth.state.value as? TizenAuthState.SignedOut)?.askServer == false }
            tv.waitForText("Can’t reach Quay")
            tv.picture("3-unreachable")
            expect("https://127.0.0.1:1", ServerAddress(typing).load(), "kept")
        }
    }
    screen("the code shows, the address can be changed, and Back returns to the code") {
        withTv(server.Url, data, pictures) { tv ->
            tv.waitForText("ABCD-EFGH")
            tv.goTo("Sign in on this TV", listOf(Key.DirectionUp))
            tv.picture("4-code")
            tv.press(Key.Enter)
            expect(listOf("https://quay.example.test/pair"), tv.opened, "opened in the TV's browser")
            tv.goTo("Server address", listOf(Key.DirectionDown))
            tv.press(Key.Enter)
            tv.waitForText("[${server.Url}]")
            tv.picture("5-change-address")
            tv.back()
            tv.waitForText("ABCD-EFGH")
            expect(false, tv.left, "left the app")
        }
    }
    screen("an approval signs in") {
        withTv(server.Url, data, pictures) { tv ->
            tv.waitForText("ABCD-EFGH")
            server.AnswerNextPoll("approved")
            tv.waitFor("signed-in profile") { tv.auth.state.value is TizenAuthState.SignedIn }
            tv.auth.actions(CoroutineScope(Dispatchers.Default)).add()
            tv.waitForText("Back to profiles")
            tv.goTo("Back to profiles", listOf(Key.DirectionUp, Key.DirectionRight))
            tv.picture("6-second-profile")
            server.AnswerNextPoll("approved-bob")
            tv.waitFor("second profile") { (tv.auth.state.value as? TizenAuthState.SignedIn)?.name == "Bob" }
        }
    }
    screen("the picker shows both profiles, and the remote picks one") {
        withTv(server.Url, data, pictures) { tv ->
            tv.waitForText("Bob")
            tv.waitForText("Alice Ö.")
            tv.picture("7-profiles")
            tv.goTo("Bob", listOf(Key.DirectionRight))
            tv.press(Key.Enter)
            tv.waitFor("Bob's profile") { (tv.auth.state.value as? TizenAuthState.SignedIn)?.name == "Bob" }
        }
    }
    server.Picture = testPicture()
    artworkFrom(server.Url + "/images")
    withTv(server.Url, data, pictures) { tv -> pages(tv, sync) }
    server.Dispose()
    sync.Dispose()
    println(if (failed == 0) "All passed" else "$failed failed")
    if (failed > 0) System.Environment.Exit(1)
}
