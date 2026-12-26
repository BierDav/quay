import Quay.FakeServer.FakeQuay
import Quay.FakeServer.TestLibrary
import Quay.FakeSync.FakeSync
import System.IO.Directory
import System.IO.File
import System.IO.Path
import System.Threading.Monitor
import System.Threading.Thread
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.host.ClrComposeHost
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.DefaultArchitectureComponentsOwner
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.ImageResult
import coil3.svg.SvgDecoder
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dotktx.compose.tizen.player.ERROR_CODEC
import dotktx.compose.tizen.player.ERROR_NETWORK
import dotktx.compose.tizen.player.ERROR_UNKNOWN
import dotktx.compose.tizen.player.TvPlayers
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.jetbrains.skia.impl.NativeReleaseQueue
import quay.data.di.ActiveProfileHost
import quay.data.sync.QuayConnectionFactory
import quay.tizen.FileUiStateStorage
import quay.tizen.LocalTrailerResolver
import quay.tizen.QuayTizenApp
import quay.tizen.QuayTizenRemote
import quay.tizen.ReportFailure
import quay.tizen.SurroundSound
import quay.tizen.installImageLoader
import quay.tizen.auth.ProfileStore
import quay.tizen.auth.ServerAddress
import quay.tizen.auth.TizenAuth
import quay.tizen.auth.TizenAuthState
import quay.ui.i18n.FileLanguageStore
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.TvTranslations
import quay.youtube.YouTubeStreamResolver

/** Of the pictures; smaller under QEMU, where drawing is slow. */
private var height = 1080
private val width get() = height * 16 / 9
internal const val FRAME_MS = 16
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

/**
 * Knows every window's semantics, to read what is on the screen. Like the TV's host, it has view models of its own: the ones
 * [PlatformContext.Empty] has are the same for all, so that a TV would get Home's list from the one before, which is closed.
 */
private class Platform : PlatformContext.Empty() {
    val owners = ArrayList<SemanticsOwner>()

    override val architectureComponentsOwner =
        DefaultArchitectureComponentsOwner(enforceMainThread = false).apply { setLifecycleState(Lifecycle.State.RESUMED) }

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

/** Takes as long as a TV's storage can to keep the address, and fails the first time. */
private class SlowAddress(dir: String) : ServerAddress(dir, "") {
    private var failed = false

    override fun save(server: String) {
        Thread.Sleep(500)
        if (!failed) {
            failed = true
            throw IllegalStateException("The storage is full")
        }
        super.save(server)
    }
}

/** One run of the app on a TV whose data folder is [dir], with the server's [address] and, if [android], Android TV's screens. */
internal class Tv(address: ServerAddress, dir: String, private val pictures: String, android: Boolean, schmaeh: String) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val profiles = ActiveProfileHost()
    private val work = Work()
    private val platform = Platform()
    private val surface = Surface.makeRasterN32Premul(width, height)
    private var time = 0L

    /** Compose wants a frame; it may say so from another thread. */
    @Volatile
    private var changed = true

    /** What ended the app. Without this, its last picture would only fail the next steps. */
    @Volatile
    private var failure: Throwable? = null
    var left = false
    val player = FakePlayer()

    val opened = ArrayList<String>()
    val auth = TizenAuth(profiles, QuayConnectionFactory(dir), ProfileStore(dir), address, "Wohnzimmer")
    val language = LanguageSettings(FileLanguageStore(dir, scope))
    private val translations = TvTranslations(Path.Combine(dir, "translations"), scope, schmaeh, checkEvery = 200.milliseconds, retryEvery = 200.milliseconds)
    private val tizen = QuayTizenRemote({ left = true }, { opened.add(it) })
    private val host = ClrComposeHost({ work.post(it) }, width, height, 1f, platform) { changed = true }

    init {
        TvPlayers.attach(player)
        val youtube = YouTubeStreamResolver(baseUrl = address.load().ifEmpty { "http://127.0.0.1:1" })
        host.setContent {
            ReportFailure { failure = it }
            CompositionLocalProvider(LocalTrailerResolver provides youtube) {
                QuayTizenApp(tizen, auth, FileUiStateStorage(dir), scope, language, translations, androidTvScreens = android)
            }
        }
    }

    fun frames(count: Int) {
        for (i in 1..count) {
            work.run()
            failure?.let { throw IllegalStateException("An error ended the app", it) }
            player.frame(FRAME_MS)
            time += FRAME_MS * 1_000_000L
            Snapshot.sendApplyNotifications()
            if (changed) {
                changed = false
                surface.canvas.clear(0)
                host.render(surface.canvas, time)
            }
            Thread.Sleep(FRAME_MS)
        }
    }

    /** A hidden TV still dispatches work, but its GL thread may never draw the next frame. */
    fun hideDuringPreview() {
        val before = player.opened
        platform.architectureComponentsOwner.setLifecycleState(Lifecycle.State.CREATED)
        try {
            for (step in 1..100) {
                work.run()
                if (!player.playing) break
                Thread.Sleep(FRAME_MS)
            }
            check(!player.playing) { "The preview kept playing behind another app" }
        } finally {
            platform.architectureComponentsOwner.setLifecycleState(Lifecycle.State.RESUMED)
        }
        waitFor("preview resumes") { player.playing }
        expect(before, player.opened, "the preview resumed in place")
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

    /** The names of the icons on the screen. */
    fun icons(): List<String> {
        val icons = ArrayList<String>()
        for (node in nodes()) for (icon in node.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()) icons.add(icon)
        return icons
    }

    /** The texts of the element the remote is on, and the names of its icons. An Android TV card's are under its frame, which has the focus. */
    fun focused(): String {
        val all = nodes()
        val node = all.lastOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true } ?: return "nothing"
        val texts = ArrayList<String>()
        fun add(part: SemanticsNode) {
            for (text in part.config.getOrNull(SemanticsProperties.Text) ?: emptyList()) texts.add(text.text)
            for (icon in part.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()) texts.add(icon)
            val typed = part.config.getOrNull(SemanticsProperties.EditableText)
            if (typed != null) texts.add("[" + typed.text + "]")
            for (child in part.children) add(child)
        }
        add(node)
        if (texts.isEmpty()) {
            val frame = node.boundsInRoot
            // It has grown a little.
            all.filter { it.boundsInRoot.top in frame.bottom - 12..frame.bottom + 70 && it.boundsInRoot.left in frame.left - 2..frame.left + 12 }
                .forEach { for (text in it.config.getOrNull(SemanticsProperties.Text) ?: emptyList()) texts.add(text.text) }
        }
        return if (texts.isEmpty()) "something at ${node.boundsInRoot}" else texts.joinToString(" ")
    }

    fun waitFor(what: String, met: () -> Boolean) {
        var waited = 0
        while (!met()) {
            if (waited > PATIENCE_MS) throw IllegalStateException("No $what. On the screen: ${texts()}, focus on ${focused()}")
            frames(1)
            waited += FRAME_MS
        }
    }

    /** Whether [text] is gone: a page stays in the tree while another is over it, but not once it has closed. */
    fun waitForNo(text: String) = waitFor("end of \"$text\"") { texts().none { text in it } }

    fun waitForText(text: String) = waitFor("\"$text\"") { texts().any { text in it } }

    fun press(key: Key, codePoint: Int = 0) {
        send(key, codePoint)
        frames(12)
    }

    /** The keys one frame after the other, as somebody in a hurry presses them. */
    fun atOnce(keys: List<Key>) {
        for (key in keys) {
            send(key)
            frames(1)
        }
        frames(12)
    }

    private fun send(key: Key, codePoint: Int = 0) {
        host.sendKey(key.keyCode, down = true, codePoint = codePoint)
        host.sendKey(key.keyCode, down = false, codePoint = codePoint)
    }

    /**
     * For what goes away with the player's controls, three seconds of the real clock after the key: under QEMU that can be fewer frames
     * than [press] draws. So this looks after every frame, and presses again when nothing came of it.
     */
    fun pressUntil(what: String, key: Key, met: () -> Boolean) {
        for (i in 1..5) {
            send(key)
            for (frame in 1..30) {
                frames(1)
                if (met()) return
            }
        }
        throw IllegalStateException("No $what. On the screen: ${texts()}, focus on ${focused()}")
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
     * Opens a page from the rail, whatever has the focus. It comes from another page: OK on the one that shows leads back to where
     * the remote was on it, not to where it starts.
     * A test that failed may have left the player open, which would keep the remote's keys from this test too.
     */
    fun open(page: String) {
        if (failed > 0 && player.isOpen && !player.cropped) {
            media("XF86AudioStop")
            waitFor("closed player after a failed test") { !player.isOpen || player.cropped }
        }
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
        save(surface, Path.Combine(pictures, "$name.png"))
        println("      $name: ${texts()}, focus on ${focused()}")
    }

    /** A media key, by the TV's name for it. */
    fun media(name: String) {
        tizen.onKey(name)
        frames(12)
    }

    /** Whether the TV's video shows through at a point, in percent: nothing is drawn there. */
    fun isHole(x: Int, y: Int): Boolean =
        Bitmap.makeFromImage(surface.makeImageSnapshot()).getColor(width * x / 100, height * y / 100) == 0

    /** Sample the video away from the copy and the dark edges after the preview has faded in. */
    fun checkPreviewVisible() {
        frames(40)
        val bounds = player.place.split(" ").map { it.toInt() }
        val x = bounds[0] + bounds[2] * 85 / 100
        val y = bounds[1] + bounds[3] * 35 / 100
        val alpha = Bitmap.makeFromImage(surface.makeImageSnapshot()).getColor(x, y) ushr 24
        check(alpha < 128) { "Home covers the video at $x,$y (alpha $alpha, bounds ${player.place})" }
    }

    fun close() {
        host.close()
        platform.architectureComponentsOwner.setLifecycleState(Lifecycle.State.DESTROYED)
        TvPlayers.detach()
        scope.cancel()
        // Or its profile's sync goes on, and the next run's waits for it.
        runBlocking { profiles.close() }
    }
}

internal fun save(surface: Surface, path: String) {
    val png = checkNotNull(surface.makeImageSnapshot().encodeToData()).bytes
    File.WriteAllBytes(path, UByteArray(png.size) { png[it].toUByte() })
}

private var failed = 0

internal fun screen(name: String, body: () -> Unit) {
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

internal fun withTv(
    builtIn: String,
    dir: String,
    pictures: String,
    android: Boolean = false,
    schmaeh: String = NO_SCHMAEH,
    body: (Tv) -> Unit,
) = withTv(ServerAddress(dir, builtIn), dir, pictures, android, schmaeh, body)

private fun withTv(
    address: ServerAddress,
    dir: String,
    pictures: String,
    android: Boolean = false,
    schmaeh: String = NO_SCHMAEH,
    body: (Tv) -> Unit,
) {
    val tv = Tv(address, dir, pictures, android, schmaeh)
    try {
        body(tv)
    } finally {
        tv.close()
    }
}

internal fun expect(expected: Any?, actual: Any?, what: String) =
    check(expected == actual) { "$what: expected $expected, was $actual" }

/** A page of Quay, reached with the remote from the rail. When something is missing, the picture shows what was there. */
internal fun page(tv: Tv, name: String, rail: String?, body: () -> Unit) = screen(name) {
    try {
        if (rail != null) tv.open(rail)
        body()
    } catch (
        @Suppress("TooGenericExceptionCaught") e: Throwable,
    ) {
        tv.picture("failed-" + name.replace(Regex("[^A-Za-z0-9._-]+"), "-"))
        throw e
    }
}

/** From Home's button to the second card of the row below it: the film watched last is the first. */
private val TO_SECOND_CARD = listOf(Key.DirectionDown, Key.DirectionRight)

/** Quay's pages, one after the other in the same run. */
@Suppress("LongMethod") // One page after the other.
private fun pages(tv: Tv, sync: FakeSync, server: FakeQuay) {
    val down = listOf(Key.DirectionDown)
    page(tv, "Home opens for the profile", null) {
        tv.waitForText("Bob")
        tv.goTo("Bob", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("Start watching")
        // Only the desktop layout has arrows beside the first picture's dots. A phone's would be far too large on a TV.
        tv.waitFor("desktop layout") { "Next featured title" in tv.icons() }
        tv.picture("8-home")
        tv.checkPreview(muted = true)
    }
    page(tv, "a title opens before it has synced, and Back returns", "Home") {
        tv.goTo("More", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitFor("focus on Back") { tv.focused() == "Back" }
        tv.waitFor("preview released behind the page") { !tv.player.isOpen }
        tv.picture("20-not-synced")
        tv.back()
        tv.waitFor("focus on Home's page") { tv.focused() != "Back" }
        expect(false, tv.left, "left the app")
    }
    page(tv, "Home fills from the sync, and shows the feed", "Home") {
        check("Harbour" !in tv.texts()) { "the library is there before its sync: ${tv.texts()}" }
        TestLibrary.Fill(sync, true) // what an admin adds and Bob watches elsewhere, meanwhile
        tv.waitForText("2 h 16 min") // the film's length, beside the first picture
        tv.waitForText("Low tide") // the row below, which may come later: until then the remote goes on to the next one
        tv.picture("9-home")
        tv.goTo("Harbour", down)
        // Its rows come through Dispatchers.Main, which is another one for each scene, and this isn't the first.
        tv.waitForText("Your library")
        tv.picture("9-home-library")
        tv.goTo("Film", down)
        tv.waitForText("Im Trend")
        tv.picture("10-home-feed")
    }
    page(tv, "a film opens from Home", "Home") {
        tv.goTo("More", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("A hacker learns the truth.")
        tv.waitFor("focus on Watch now") { "Watch now" in tv.focused() }
        tv.picture("11-film")
    }
    reviews(tv)
    playing(tv)
    page(tv, "a series opens with its episodes", "Home") {
        openSeries(tv)
        tv.picture("13-series")
        tv.goTo("Trailer", listOf(Key.DirectionUp))
        tv.picture("13-series-trailer")
        tv.playTrailer(server)
        tv.focusFirstEpisode()
        tv.picture("14-episode")
        tv.goTo("S01E02", listOf(Key.DirectionRight))
        tv.picture("14-episodes")
        tv.back()
    }
    nextEpisodes(tv, server)
    page(tv, "Search finds something", "Search") {
        tv.waitForText("Trending now")
        tv.picture("15-search")
        tv.goTo("[]", listOf(Key.DirectionRight, Key.DirectionUp))
        tv.type("matrix")
        tv.waitForText("Results")
        tv.picture("16-results")
        tv.goTo("1999", down)
        tv.picture("16-result")
    }
    page(tv, "Account and Settings open", "Account") {
        tv.waitForText("Alice Ö.")
        tv.picture("17-account")
        tv.goTo("Settings", listOf(Key.DirectionRight, Key.DirectionUp))
        tv.picture("17-account-button")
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

/** What others wrote about the film whose page is open. */
private fun reviews(tv: Tv) {
    page(tv, "a review opens from the film's page, scrolls, and Back returns to its card", null) {
        tv.goTo("Noel Winter", listOf(Key.DirectionDown))
        check("Noel Winter" in tv.focused() && "Dec 24, 2023" in tv.focused() && "8.5/10" in tv.focused()) { "The card: ${tv.focused()}" }
        tv.picture("11-reviews")
        tv.press(Key.Enter)
        tv.waitForText("Scan to read it on TMDB")
        tv.waitFor("focus on the text") { "The end of it." in tv.focused() }
        tv.picture("11-review-open")
        for (i in 1..3) tv.press(Key.DirectionDown)
        tv.picture("11-review-scrolled")
        tv.back()
        tv.waitForNo("Scan to read it on TMDB")
        tv.waitFor("focus on the card") { "Noel Winter" in tv.focused() }
        tv.goTo("Watch now", listOf(Key.DirectionUp))
    }
}

/** The series' page, from Home. Its card there names an episode too, "S1 E1 · High tide", so only the focus tells that the page is open. */
private fun openSeries(tv: Tv) {
    tv.goTo("Harbour", TO_SECOND_CARD)
    tv.press(Key.Enter)
    tv.waitFor("focus on the page's button") { "S1 · E" in tv.focused() }
}

/** The episode to resume can be at the left margin when Down enters the row. */
private fun Tv.focusFirstEpisode() {
    goTo("S01E", listOf(Key.DirectionDown))
    goTo("S01E01", listOf(Key.DirectionLeft))
}

/** From Home, plays the series from its first episode to its last. */
private fun nextEpisodes(tv: Tv, server: FakeQuay) {
    val player = tv.player
    // The credits are the last 20 seconds: nobody marked them.
    val beforeCredits = DURATION_MS - 21_000
    fun firstEpisode() {
        openSeries(tv)
        tv.focusFirstEpisode()
    }
    page(tv, "another app takes the player, and only that episode goes on in stereo", "Home") {
        firstEpisode()
        tv.plays(SURROUND, STEREO) { player.fail(ERROR_UNKNOWN, "The TV took the player away (ResourceConflict)") }
        tv.back()
    }
    page(tv, "a film without surround sound that the TV can't play says nothing about the others", null) {
        openFilmAgain(tv)
        tv.plays(SURROUND, STEREO, from = 600_000) { player.fail(ERROR_CODEC, "CodecNotSupported") }
        tv.back()
    }
    page(tv, "a TV that fails on surround sound gets stereo, from then on at once", "Home") {
        firstEpisode()
        player.stereoOnly = true
        tv.plays(SURROUND, STEREO)
        tv.back()
        // The next page counts the streams: one for each episode, in stereo.
    }
    page(tv, "in the credits, the next episode starts by itself", "Home") {
        firstEpisode()
        val before = player.opened
        tv.press(Key.Enter)
        tv.waitFor("first episode") { player.opened == before + 1 && player.playing && player.positionMs > 1_000 }
        player.playedTo(beforeCredits)
        tv.waitForText("Next episode")
        tv.picture("21-next-episode")
        // Where Bob stopped elsewhere, at 15 minutes.
        tv.waitFor("second episode") { player.opened == before + 2 && player.playing && player.positionMs in 901_000..960_000 }
    }
    page(tv, "with autoplay turned off, the next episode waits", null) {
        val before = player.opened
        tv.media("XF86AudioPause")
        tv.press(Key.DirectionDown)
        tv.waitFor("focus on Play") { tv.focused() == "Play" }
        tv.goTo("Playback settings", listOf(Key.DirectionUp, Key.DirectionRight, Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("Autoplay")
        tv.goTo("Autoplay", listOf(Key.DirectionDown))
        tv.picture("22-autoplay-on")
        tv.press(Key.Enter)
        tv.waitFor("saved setting") { server.RequestCount("putProfileSettings") == 1 }
        val body: String = server.Bodies("putProfileSettings")
        check("\"autoplayNext\":false" in body) { "sent: $body" }
        tv.frames(20)
        tv.picture("23-autoplay-off")
        tv.back()
        tv.media("XF86AudioPlay")
        player.playedTo(beforeCredits)
        tv.waitForText("Next episode")
        // It would count down for five seconds.
        tv.frames(8_000 / FRAME_MS)
        tv.picture("24-next-episode-waits")
        expect(before, player.opened, "streams opened")
        expect(true, player.playing, "the credits play")
        tv.pressUntil("focus on the button", Key.DirectionDown) { tv.focused().startsWith("Next episode") }
        tv.press(Key.Enter)
        tv.waitFor("third episode") { player.opened == before + 1 && player.playing }
        tv.media("XF86AudioStop")
        tv.waitFor("closed player") { !player.isOpen }
        tv.back()
    }
}

private const val FILM = "https://stream.example.test/film.m3u8"
private const val STEREO = "$FILM?video=hevc"
private const val SURROUND = "$FILM?surround=only&video=hevc"
private val full get() = "0 0 $width $height"

/** The first slide starts two minutes into the film. The host gives it a clipped rectangle of its own. */
internal fun Tv.checkPreview(muted: Boolean) {
    waitFor("Home preview at its start position") {
        player.playing && player.positionMs >= 120_000L && player.cropped && player.place != full
    }
    expect("open $STEREO", player.asked.last { it.startsWith("open ") }, "preview stream")
    expect(if (muted) 0f else 1f, player.volume, "preview volume")
    checkPreviewVisible()
    val count = player.opened
    player.playedTo(146_000L)
    waitFor("preview loops back to the clip") { player.positionMs in 120_000L..124_000L }
    expect(count, player.opened, "same stream after looping")
}

/** Start from the series' Trailer button, dock, restore, then close and return to the same button. */
internal fun Tv.playTrailer(server: FakeQuay) {
    opened.clear()
    val starts = server.RequestCount("startPlayback")
    for (progressive in listOf(false, true)) {
        server.ProgressiveTrailer = progressive
        val url = if (progressive) "https://media.test/videoplayback?sig=c%2Fd" else "https://media.test/master.m3u8?sig=a%2Fb"
        val before = player.asked.size
        server.RefuseTrailer = !progressive
        press(Key.Enter)
        if (!progressive) {
            waitForText("Playback stopped")
            expect(before, player.asked.size, "player commands while the trailer is unavailable")
            expect(emptyList<String>(), opened, "browser links on failure")
            server.RefuseTrailer = false
        }
        waitFor("trailer playing") { player.playing && player.positionMs > 500 && player.place == full }
        expect(listOf("open $url"), player.asked.drop(before).filter { it.startsWith("open ") }, "trailer source")
        expect(null, player.openHeaders, "trailer headers")
        expect(0L, player.openPosition, "trailer start")
        if (!progressive) {
            player.playedTo(45_000)
            waitFor("hidden trailer controls") { "Video" in focused() && "Pause" !in focused() && isHole(50, 50) }
            back()
            waitFor("docked trailer and focus on Trailer") {
                player.playing && player.place != full && player.place.isNotEmpty() && "Trailer" in focused()
            }
            media("XF86AudioPlay")
            waitFor("full screen trailer") { player.place == full && player.playing }
            val opens = player.opened
            player.fail(ERROR_CODEC, "VideoCodecNotSupported")
            waitFor("MP4 retry after the TV rejected HLS") { player.opened > opens && player.playing }
            expect("open https://media.test/videoplayback?sig=c%2Fd", player.asked.last { it.startsWith("open ") }, "codec retry")
            expect(null, player.openHeaders, "MP4 retry headers")
        }
        media("XF86AudioStop")
        waitFor("closed trailer and focus on Trailer") { !player.isOpen && "Trailer" in focused() }
    }
    server.ProgressiveTrailer = false
    expect(starts, server.RequestCount("startPlayback"), "Quay playback requests")
    expect(emptyList<String>(), opened, "browser links")
}

/** The film's page from Home, after the player closed. */
private fun openFilmAgain(tv: Tv) {
    tv.open("Home")
    tv.goTo("More", listOf(Key.DirectionRight))
    tv.press(Key.Enter)
    tv.waitForText("A hacker learns the truth.")
    tv.waitFor("focus on Continue watching") { "Continue watching" in tv.focused() }
}

/** The player, from the film's page on, which is open. */
@Suppress("LongMethod") // One thing after the other.
private fun playing(tv: Tv) {
    val player = tv.player
    page(tv, "a film plays, and its picture shows through the app", null) {
        tv.press(Key.Enter)
        tv.waitFor("playing film") { player.playing && player.positionMs > 1_000 }
        check(player.asked.last { it.startsWith("open ") } == "open $SURROUND") { "asked: ${player.asked}" }
        expect(full, player.place, "the video's place")
        tv.waitFor("hidden controls") { tv.isHole(50, 50) && tv.isHole(50, 93) }
    }
    page(tv, "the remote pauses, seeks and picks subtitles", null) {
        tv.press(Key.Enter)
        expect(false, player.playing, "playing after OK")
        tv.picture("12-player-paused")
        tv.media("XF86AudioPlay")
        expect(true, player.playing, "playing after Play")
        tv.media("XF86AudioPause")
        expect(false, player.playing, "playing after Pause")
        tv.media("XF86PlayBack")
        expect(true, player.playing, "playing after Play/Pause")
        tv.waitFor("film that goes on") { player.positionMs > 2_000 }
        // Playing, the player hides its controls after three seconds, however few pictures those are under QEMU. Paused, they stay.
        tv.media("XF86AudioPause")
        tv.waitFor("running clock") { tv.texts().any { it.startsWith("00:0") && !it.startsWith("00:00") } }
        val before = player.positionMs
        for (i in 1..3) tv.press(Key.DirectionRight)
        tv.waitFor("seek ahead") { player.positionMs > before + 20_000 }
        // The seeker keeps Left, Right and Down to itself; Back leaves it, and Down then goes to the play button.
        tv.waitFor("focus on Seek") { tv.focused() == "Seek" }
        tv.back()
        tv.press(Key.DirectionDown)
        tv.waitFor("focus on Play") { tv.focused() == "Play" }
        tv.goTo("Audio and subtitles", listOf(Key.DirectionUp, Key.DirectionRight, Key.DirectionRight))
        tv.press(Key.Enter)
        tv.frames(30)
        tv.picture("12-player-options")
        tv.goTo("English", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("in two lines")
        tv.back()
        tv.waitFor("focus back on the button") { tv.focused() == "Audio and subtitles" }
        // The TV's player reports no video tracks, so the settings must not offer a choice of resolution, which would do nothing.
        tv.goTo("Playback settings", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("Video size")
        tv.waitForText("Speed")
        check(tv.texts().none { it == "Resolution" || it == "Auto" }) { "The settings: ${tv.texts()}" }
        tv.picture("12-player-settings")
        tv.back()
        tv.waitFor("focus back on the settings' button") { tv.focused() == "Playback settings" }
        tv.media("XF86AudioPlay")
        tv.waitFor("controls that hide while it plays, and the focus back on the video") {
            "Video" in tv.focused() && "Pause" !in tv.focused() && tv.isHole(50, 50)
        }
        tv.picture("12-player-subtitle")
    }
    page(tv, "Back docks the player, and Back at Home brings it back", null) {
        tv.back()
        expect(true, player.playing, "plays on in the corner")
        tv.waitForText("A hacker learns the truth.")
        tv.picture("12-player-docked")
        check(player.place != full && player.place != "") { "The video is at \"${player.place}\"" }
        tv.back()
        tv.waitForNo("A hacker learns the truth.")
        tv.back()
        tv.waitFor("full screen") { player.place == full }
        expect(false, tv.left, "left the app")
    }
    page(tv, "Play and Play/Pause bring the docked player back, and it plays on", null) {
        for (key in listOf("XF86PlayBack", "XF86AudioPlay")) {
            tv.waitFor("hidden controls") { "Video" in tv.focused() && "Pause" !in tv.focused() && tv.isHole(50, 50) }
            tv.back()
            tv.waitFor("docked player") { player.place != full && player.place != "" }
            tv.media(key)
            tv.waitFor("full screen after $key") { player.place == full }
            expect(true, player.playing, "plays on after $key")
        }
    }
    page(tv, "Stop closes the player, and the film goes on from there", null) {
        val stopped = player.positionMs
        val commands = player.asked.size
        tv.media("XF86AudioStop")
        // Home can already be playing its own preview by the time the key returns.
        tv.waitFor("closed film") { "close" in player.asked.drop(commands) }
        tv.checkPreview(muted = true)
        openFilmAgain(tv)
        tv.press(Key.Enter)
        tv.waitFor("film where it was") { player.playing && player.positionMs > stopped - 10_000 }
        tv.media("XF86AudioStop")
        tv.waitFor("closed player") { !player.isOpen }
    }
    page(tv, "after a lost connection, a film that stands still goes on in stereo from where it was", null) {
        val ten = 600_000L
        openFilmAgain(tv)
        tv.plays(SURROUND, SURROUND, STEREO, from = ten) {
            player.playedTo(ten)
            tv.waitFor("film that goes on") { player.positionMs > ten + 1_000 }
            player.fail(ERROR_NETWORK, "ConnectionFailed")
            player.starves = true
            // The session waits for 15 s of the real clock, in which QEMU draws few frames.
            for (look in 1..1_000) if (player.asked.last { it.startsWith("open ") } != "open $STEREO") tv.frames(4)
            player.starves = false
        }
        openFilmAgain(tv)
        tv.plays(STEREO, from = ten)
        tv.back()
        tv.waitForNo("A hacker learns the truth.")
    }
}

/**
 * OK, on the button that plays a video, with [trouble] once it plays, until it goes on from the last of [streams], at [from] or a little
 * later. Then closes it.
 */
private fun Tv.plays(vararg streams: String, from: Long = 0, trouble: () -> Unit = {}) {
    val before = player.opened
    press(Key.Enter)
    waitFor("video") { player.opened > before && (player.playing || player.opened == before + streams.size) }
    trouble()
    waitFor("video that plays from the last stream") {
        player.opened >= before + streams.size && player.playing && player.positionMs > from
    }
    expect(streams.map { "open $it" }, player.asked.filter { it.startsWith("open ") }.drop(before), "streams")
    check(player.positionMs < from + 60_000) { "It goes on at ${player.positionMs}, not $from" }
    media("XF86AudioStop")
    waitFor("closed player") { !player.isOpen }
}

/** Which streams the TV is asked to play after which failure. */
private fun surround() {
    val network = VideoPlayerError.NetworkError("ConnectionFailed")
    val taken = VideoPlayerError.UnknownError("The TV took the player away (ResourceConflict)")
    val codec = VideoPlayerError.CodecError("AudioCodecNotSupported")
    val picture = VideoPlayerError.CodecError("VideoCodecNotSupported")

    fun after(what: String, one: Boolean, others: Boolean, vararg errors: VideoPlayerError?, has: Boolean = true) {
        val sound = SurroundSound()
        sound.address("one", FILM)
        sound.address("two", FILM) // as the next episode, which is opened while the first one still plays
        for (error in errors) sound.failed("one", error, has)
        expect(if (one) "$FILM?surround=only" else FILM, sound.address("one", FILM), "$what, the video itself")
        expect(if (others) "$FILM?surround=only" else FILM, sound.address("two", FILM), "$what, another one")
    }
    after("nothing", one = true, others = true)
    after("a lost connection", one = true, others = true, network, network)
    after("a standstill", one = false, others = true, null)
    after("a standstill after a lost connection", one = false, others = true, network, null)
    after("another app that took the player", one = false, others = true, taken)
    after("a sound the TV can't play", one = false, others = false, codec)
    after("a codec it can't play, without surround sound", one = false, others = true, codec, has = false)
    after("a picture it can't play", one = false, others = true, picture)
    after("a codec it can't play in stereo", one = false, others = true, null, codec)
}

/** Artwork comes from [server] instead of TMDB, which the tests must never ask. The parts are those of TizenImages.kt. */
internal fun artworkFrom(server: String) {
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
internal fun testPicture(): UByteArray {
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
    if (args.size > 1) height = args[1].toInt()
    val base = System.AppContext.BaseDirectory
    val server = FakeQuay(Path.Combine(base, "responses"), Path.Combine(pictures, "requests.jsonl"))
    val sync = FakeSync()
    server.Sync = sync
    server.OtherPolls = "pending"
    val typing = Directory.CreateTempSubdirectory("quay-typing").FullName
    val data = Directory.CreateTempSubdirectory("quay-screens").FullName

    homesLibrary()
    if (args.size > 2 && args[2] == "android") {
        androidTv(pictures, server, sync)
        end()
    }
    if (args.size > 2 && args[2] == "translations") {
        translations(pictures, server)
        end()
    }
    if (args.size > 2 && args[2] == "errors") {
        failures(pictures)
        end()
    }
    if (args.size > 2 && (args[2] == "fonts" || args[2] == "system-fonts")) {
        fonts(pictures, ofSystem = args[2] == "system-fonts")
        end()
    }
    screen("the image loader is set up") {
        installImageLoader(Path.Combine(data, "images"))
        expect(1000L, NativeReleaseQueue.minPixelCollectIntervalMillis, "least time between collections for bitmaps")
    }
    screen("which failures end surround sound, and for which videos") { surround() }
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
    screen("the remote still works after the address took long to save") {
        val slow = Directory.CreateTempSubdirectory("quay-slow").FullName
        withTv(SlowAddress(slow), slow, pictures) { tv ->
            tv.waitForText("Server address")
            tv.goTo("[]", listOf(Key.DirectionUp))
            tv.type("https://127.0.0.1:1")
            tv.press(Key.Enter)
            tv.waitForText("Could not save the server address.")
            tv.goTo("[https://127.0.0.1:1]", listOf(Key.DirectionUp))
            tv.press(Key.Enter)
            tv.waitForText("Can’t reach Quay")
            tv.goTo("Server address", listOf(Key.DirectionDown))
            tv.press(Key.Enter)
            tv.waitForText("[https://127.0.0.1:1]")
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
    withTv(server.Url, data, pictures) { tv -> pages(tv, sync, server) }
    if (args.size < 3) {
        failures(pictures)
        translations(pictures, server)
        fonts(pictures)
    }
    server.Dispose()
    sync.Dispose()
    end()
}

private fun end() {
    println(if (failed == 0) "All passed" else "$failed failed")
    System.Environment.Exit(if (failed == 0) 0 else 1)
}
