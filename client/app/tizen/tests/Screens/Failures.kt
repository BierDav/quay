import System.Threading.Thread
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Surface
import quay.data.model.TitleId
import quay.data.repository.LibraryRepository
import quay.tizen.FailurePage
import quay.tizen.QuayTizenRemote
import quay.tizen.ReportFailure
import quay.tizen.ReportingLibrary
import quay.tizen.scene.GuardedContent
import quay.ui.shared.home.HomeViewModel
import tvscene.SceneEnvironment
import tvscene.SceneGl
import tvscene.SceneKey
import tvscene.SceneResources
import tvscene.compose.ComposeContent

private const val OK = 5
private const val RIGHT = 4
private const val SECOND = 60

internal object NoGl : SceneGl {
    override fun bindFramebuffer(framebuffer: Int) = Unit
    override fun viewport(x: Int, y: Int, width: Int, height: Int) = Unit
    override fun scissor(x: Int, y: Int, width: Int, height: Int) = Unit
    override fun noScissor() = Unit
    override fun getInteger(name: Int): Int = 0
    override fun hasContext(): Boolean = false
    override fun clear(red: Float, green: Float, blue: Float, alpha: Float) = Unit
}

internal object NoResources : SceneResources {
    override fun read(name: String): ByteArray = ByteArray(0)
}

/** The app's window with pages that break in the way [how] says, the first time they show. */
private class Breaking(private val how: String, private val reportBreaks: Boolean = false) {
    val host = FakePlayer()
    var opened = 0
        private set
    val reported = ArrayList<String>()
    private val environment = SceneEnvironment(host, NoGl, NoResources, 0L, 1920, 1080, 2f, null, null, "de-AT")
    private val surface = Surface.makeRasterN32Premul(1920, 1080)
    private val remote = QuayTizenRemote({ host.exit() }, { })
    private var time = 0L
    private val content = GuardedContent(
        host,
        pages = { failed ->
            opened++
            val breaks = opened == 1
            ComposeContent(environment) {
                ReportFailure(failed)
                if (breaks) Broken(how)
            }
        },
        sorry = { error, again -> ComposeContent(environment) { FailurePage(remote, error.toString(), again) } },
        report = {
            reported.add(it.message.orEmpty())
            if (reportBreaks) error("the report")
        },
    )

    init {
        content.resize(1920, 1080, 2f)
        frames(SECOND)
    }

    fun frames(count: Int) {
        for (i in 1..count) {
            time += 16_000_000L
            content.draw(surface.canvas, time)
            content.spareTime()
            Thread.Sleep(2)
        }
    }

    fun press(key: Int) {
        for (action in 0..1) content.key(SceneKey(key, action, false, time / 1_000_000, null))
        frames(SECOND)
    }

    /** Whether the failure page shows: it is the only one that draws something. */
    fun apologizes(): Boolean {
        val bitmap = Bitmap.makeFromImage(surface.makeImageSnapshot())
        return bitmap.getColor(960, 20) != 0
    }

    fun save(path: String) = save(surface, path)

    fun close() = content.dispose()
}

private fun message(how: String) = "broken: $how"

@Composable
private fun Broken(how: String) {
    when (how) {
        "an effect" -> LaunchedEffect(Unit) {
            delay(50)
            error(message(how))
        }
        "composing" -> error(message(how))
        "drawing" -> Box(Modifier.drawBehind { error(message(how)) })
    }
}

/** A library that fails when it is read. */
private object BrokenLibrary : LibraryRepository {
    override fun watchLibrary() = flow<Nothing> { error("the library") }

    override fun watchNewest(limit: Int) = flow<Nothing> { error("the newest") }

    override fun watchTitle(titleId: TitleId) = flow<Nothing> { error("the title") }
}

/**
 * Home's view model collects in a scope of its own, whose errors nobody would hear of. Before any page: Compose takes the main dispatcher,
 * which that scope uses, and runs it only while a page shows.
 */
internal fun homesLibrary() = screen("an error while Home reads the library reaches the app") {
    val heard = MutableStateFlow(emptyList<String>())
    val app = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, e -> heard.update { it + e.message.orEmpty() } })
    val home = HomeViewModel(ReportingLibrary(BrokenLibrary, app))
    val page = CoroutineScope(Dispatchers.Default).launch { home.newest.collect {} }
    runBlocking { withTimeout(10_000) { heard.first { it.isNotEmpty() } } }
    page.cancel()
    expect(listOf("the newest"), heard.value, "errors")
}

/** An error in the pages must not leave a TV with a picture that no key does anything to. */
internal fun failures(pictures: String) {
    for (how in listOf("an effect", "composing", "drawing")) {
        screen("after an error in $how the app says so, and opens again or leaves") {
            val tv = Breaking(how)
            try {
                expect(true, tv.apologizes(), "the error page shows")
                expect(listOf(message(how)), tv.reported.distinct(), "what is reported")
                tv.save("$pictures/21-error.png")
                tv.press(OK)
                expect(2, tv.opened, "opened again")
                expect(false, tv.apologizes(), "the error page still shows")
                expect(false, tv.host.left, "left the app")
            } finally {
                tv.close()
            }
            val other = Breaking(how, reportBreaks = true)
            try {
                expect(true, other.apologizes(), "the error page shows although the report failed")
                other.press(RIGHT)
                other.press(OK)
                expect(true, other.host.left, "\"Leave\" leaves the app")
            } finally {
                other.close()
            }
        }
    }
}
