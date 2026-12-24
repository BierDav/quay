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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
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
private const val ROW = 60 // in pixels, like the others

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
                val row = with(LocalDensity.current) { ROW.toDp() }
                Column(Modifier.fillMaxSize().background(Color.Black)) {
                    for ((_, family) in FAMILIES) Box(Modifier.height(row)) { Line(text, family) }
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

private class Ink(val drawn: Int, val different: Int) {
    /** Boxes in place of letters would all look the same. */
    val letters: Boolean get() = drawn > 100 && different > 100
}

/** What [one] and [other], which have as many letters, look like in each row. */
private fun compare(one: String, other: String, picture: String): List<Ink> {
    val surface = drawn(one)
    save(surface, picture)
    val first = Bitmap.makeFromImage(surface.makeImageSnapshot())
    val second = Bitmap.makeFromImage(drawn(other).makeImageSnapshot())
    val background = first.getColor(WIDTH - 1, HEIGHT - 1)
    return (0..FAMILIES.size).map { row ->
        var ink = 0
        var different = 0
        for (y in row * ROW until (row + 1) * ROW) {
            for (x in 0 until 200) {
                if (first.getColor(x, y) != background) ink++
                if (first.getColor(x, y) != second.getColor(x, y)) different++
            }
        }
        Ink(ink, different)
    }
}

/**
 * A text that names no font, or only a kind of font, must show even where the system has no font at all, as in the Tizen files
 * this runs in under QEMU. The player's subtitles are such a text. With [ofSystem] the system must have fonts, also for letters
 * that Quay's doesn't have.
 */
internal fun fonts(pictures: String, ofSystem: Boolean = false) {
    screen("text in any kind of font shows, whatever fonts the system has") {
        compare("AAAA", "BBBB", "$pictures/22-fonts.png").forEachIndexed { row, ink ->
            val name = if (row < FAMILIES.size) FAMILIES[row].first else "in a pop-up"
            check(ink.letters) { "$name: ${ink.drawn} pixels drawn, ${ink.different} of them others for another letter" }
        }
        // Letters that no font has may show as boxes, but must not end the app.
        for ((name, one, other) in listOf(Triple("Chinese", "字字字", "幕幕幕"), Triple("Korean", "가가가", "나나나"))) {
            val shows = compare(one, other, "$pictures/22-fonts-$name.png").all { it.letters }
            println("      $name letters: $shows")
            check(shows || !ofSystem) { "$name shows as boxes" }
        }
    }
    screen("a font of the system") {
        val system = PlatformContext.Empty().fontFamilyResolver
        for ((name, family) in FAMILIES) {
            val found = try {
                system.resolve(family)
                true
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Throwable,
            ) {
                println("      for $name: ${e.message}")
                false
            }
            check(found || !ofSystem) { "none for $name" }
        }
    }
}
