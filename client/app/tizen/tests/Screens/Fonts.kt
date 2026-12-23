import System.Threading.Thread
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Surface
import quay.tizen.QuayTizenRemote
import quay.tizen.TvHost
import quay.ui.i18n.InMemoryLanguageStore
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalizedQuayTheme
import tvscene.SceneEnvironment
import tvscene.compose.ComposeContent

private const val WIDTH = 960
private const val HEIGHT = 540
private const val ROW = 60

private val FAMILIES = listOf(
    "no font" to null,
    "default" to FontFamily.Default,
    "sans-serif" to FontFamily.SansSerif,
    "serif" to FontFamily.Serif,
    "monospace" to FontFamily.Monospace,
    "cursive" to FontFamily.Cursive,
)

@Composable
private fun Line(text: String, family: FontFamily?) =
    Text(text, style = TextStyle(color = Color.White, fontSize = 36.sp, fontFamily = family))

/** [text] in every family, one below the other, and last in a pop-up. */
private fun drawn(text: String): Surface {
    val surface = Surface.makeRasterN32Premul(WIDTH, HEIGHT)
    val environment = SceneEnvironment(FakePlayer(), NoGl, NoResources, 0L, WIDTH, HEIGHT, 1f, null, null, "de-AT")
    val remote = QuayTizenRemote({ }, { })
    val content = ComposeContent(environment) {
        LocalizedQuayTheme(LanguageSettings(InMemoryLanguageStore())) {
            TvHost(remote) {
                Column(Modifier.fillMaxSize().background(Color.Black)) {
                    for ((_, family) in FAMILIES) Box(Modifier.height(ROW.dp)) { Line(text, family) }
                }
                Popup(offset = IntOffset(0, FAMILIES.size * ROW)) { Line(text, null) }
            }
        }
    }
    try {
        content.resize(WIDTH, HEIGHT, 1f)
        for (frame in 1..10) {
            content.draw(surface.canvas, frame * 16_000_000L)
            Thread.Sleep(2)
        }
    } finally {
        content.dispose()
    }
    return surface
}

/**
 * A text that names no font, or only a kind of font, must show even where the system has no font at all, as in the Tizen files
 * this runs in under QEMU. The player's subtitles are such a text.
 */
internal fun fonts(pictures: String) {
    screen("text in any kind of font shows, whatever fonts the system has") {
        val a = drawn("AAAA")
        save(a, "$pictures/22-fonts.png")
        val first = Bitmap.makeFromImage(a.makeImageSnapshot())
        val second = Bitmap.makeFromImage(drawn("BBBB").makeImageSnapshot())
        val background = first.getColor(WIDTH - 1, HEIGHT - 1)
        for (row in 0..FAMILIES.size) {
            val name = if (row < FAMILIES.size) FAMILIES[row].first else "in a pop-up"
            var ink = 0
            var different = 0
            for (y in row * ROW until (row + 1) * ROW) {
                for (x in 0 until 200) {
                    if (first.getColor(x, y) != background) ink++
                    if (first.getColor(x, y) != second.getColor(x, y)) different++
                }
            }
            // Boxes in place of letters would all look the same.
            check(ink > 100 && different > 100) { "$name: $ink pixels drawn, $different of them others for another letter" }
        }
        // Letters that Quay's font doesn't have may show as boxes, but must not end the app.
        drawn("字幕 ترجمة")
        val system = PlatformContext.Empty().fontFamilyResolver
        for ((name, family) in FAMILIES) {
            val found = try {
                system.resolve(family)
                "yes"
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Throwable,
            ) {
                "no: ${e.message}"
            }
            println("      a font of the system for $name: $found")
        }
    }
}
