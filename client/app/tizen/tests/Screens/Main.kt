import Quay.FakeServer.FakeQuay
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

    /** The texts of the element the remote is on. */
    fun focused(): String {
        val node = nodes().lastOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true } ?: return "nothing"
        val texts = ArrayList<String>()
        fun add(part: SemanticsNode) {
            for (text in part.config.getOrNull(SemanticsProperties.Text) ?: emptyList()) texts.add(text.text)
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
        for (i in 0..11) if (text !in focused()) press(keys[i % keys.size])
        check(text in focused()) { "The remote doesn't reach \"$text\", it is on ${focused()}" }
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
        frames(40)
        val png = checkNotNull(surface.makeImageSnapshot().encodeToData()).bytes
        File.WriteAllBytes(Path.Combine(pictures, "$name.png"), UByteArray(png.size) { png[it].toUByte() })
        println("      $name: ${texts()}, focus on ${focused()}")
    }

    fun close() {
        host.close()
        scope.cancel()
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

/** Every page of Quay, one after the other in the same run, each reached with the remote. */
private fun pages(tv: Tv) {
    screen("Home opens for the profile") {
        tv.waitForText("Bob")
        tv.goTo("Bob", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("Matrix")
        tv.waitForText("Im Trend")
        tv.picture("8-home")
    }
    screen("a title opens from Home, and Back returns") {
        tv.goTo("More", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("Overview")
        tv.picture("9-title")
        tv.back()
        tv.waitForText("Im Trend")
        expect(false, tv.left, "left the app")
    }
    screen("Search opens and finds something") {
        tv.goTo("Search", listOf(Key.DirectionLeft, Key.DirectionDown))
        tv.press(Key.Enter)
        tv.waitForText("Search movies and shows")
        tv.picture("10-search")
        tv.goTo("[]", listOf(Key.DirectionRight, Key.DirectionUp))
        tv.type("matrix")
        tv.waitForText("Results")
        tv.picture("11-results")
    }
    screen("Account opens") {
        tv.goTo("Account", listOf(Key.DirectionLeft, Key.DirectionDown))
        tv.press(Key.Enter)
        tv.waitForText("Alice Ö.")
        tv.picture("12-account")
    }
    screen("Settings open") {
        tv.goTo("Settings", listOf(Key.DirectionRight, Key.DirectionDown))
        tv.press(Key.Enter)
        tv.waitForText("Settings")
        tv.picture("13-settings")
    }
}

fun main(args: Array<String>) {
    val pictures = args[0]
    val base = System.AppContext.BaseDirectory
    val server = FakeQuay(Path.Combine(base, "responses"), Path.Combine(pictures, "requests.jsonl"))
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
    withTv(server.Url, data, pictures) { tv -> pages(tv) }
    server.Dispose()
    println(if (failed == 0) "All passed" else "$failed failed")
    if (failed > 0) System.Environment.Exit(1)
}
