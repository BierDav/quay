import System.Threading.Thread
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import kotlinx.coroutines.delay
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Surface
import quay.tizen.FailurePage
import quay.tizen.QuayTizenRemote
import quay.tizen.ReportFailure
import quay.tizen.scene.GuardedContent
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
private class Breaking(private val how: String) {
    val host = FakePlayer()
    var opened = 0
        private set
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
    )

    init {
        content.resize(1920, 1080, 2f)
        frames(SECOND)
    }

    fun frames(count: Int) {
        for (i in 1..count) {
            time += 16_000_000L
            content.draw(surface.canvas, time)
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

@Composable
private fun Broken(how: String) {
    when (how) {
        "an effect" -> LaunchedEffect(Unit) {
            delay(50)
            error("in an effect")
        }
        "composing" -> error("while composing")
        "drawing" -> Box(Modifier.drawBehind { error("while drawing") })
    }
}

/** An error in the pages must not leave a TV with a picture that no key does anything to. */
internal fun failures(pictures: String) {
    for (how in listOf("an effect", "composing", "drawing")) {
        screen("after an error in $how the app says so, and opens again or leaves") {
            val tv = Breaking(how)
            try {
                expect(true, tv.apologizes(), "the error page shows")
                tv.save("$pictures/21-error.png")
                tv.press(OK)
                expect(2, tv.opened, "opened again")
                expect(false, tv.apologizes(), "the error page still shows")
                expect(false, tv.host.left, "left the app")
            } finally {
                tv.close()
            }
            val other = Breaking(how)
            try {
                other.press(RIGHT)
                other.press(OK)
                expect(true, other.host.left, "\"Leave\" leaves the app")
            } finally {
                other.close()
            }
        }
    }
}
