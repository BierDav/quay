package quay.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import dev.nucleusframework.mediaplayer.TvVideoOutput
import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlin.math.roundToInt

internal actual val playerOwnsSubtitles: Boolean get() = true

/**
 * The TV plays on a plane of its own under the app's window: this tells it the place and draws a transparent hole there. There is
 * one plane for all players. When this leaves, the picture goes and the sound stays.
 */
@Composable
internal actual fun PlayerVideoSurface(player: VideoPlayerState, contentScale: ContentScale, modifier: Modifier) {
    val crop = contentScale == ContentScale.Crop
    // A new node each time: only a change of its place makes one tell the TV again.
    key(player, crop) {
        DisposableEffect(Unit) { onDispose { TvVideoOutput.hide() } }
        Box(
            modifier
                .onGloballyPositioned {
                    val place = it.positionInWindow()
                    TvVideoOutput.place(place.x.roundToInt(), place.y.roundToInt(), it.size.width, it.size.height, crop)
                }
                // Before there is a video, the player's black stays.
                .drawBehind { if (player.hasMedia) drawRect(Color.Transparent, blendMode = BlendMode.Clear) },
        )
    }
}

/** In English, like the app's texts on the TV: .NET has no names of languages without ICU, which is not known to be on every TV. */
internal actual fun displayLanguage(tag: String): String {
    val language = tag.substringBefore('-').substringBefore('_').lowercase()
    return LANGUAGES.firstOrNull { language in it.codes }?.name ?: tag
}

/** [codes] are those of ISO 639-1 and 639-2: streams have either. */
private class LanguageName(val name: String, vararg val codes: String)

private val LANGUAGES = listOf(
    LanguageName("Arabic", "ar", "ara"),
    LanguageName("Bosnian", "bs", "bos"),
    LanguageName("Bulgarian", "bg", "bul"),
    LanguageName("Catalan", "ca", "cat"),
    LanguageName("Chinese", "zh", "zho", "chi"),
    LanguageName("Croatian", "hr", "hrv"),
    LanguageName("Czech", "cs", "ces", "cze"),
    LanguageName("Danish", "da", "dan"),
    LanguageName("Dutch", "nl", "nld", "dut"),
    LanguageName("English", "en", "eng"),
    LanguageName("Estonian", "et", "est"),
    LanguageName("Finnish", "fi", "fin"),
    LanguageName("French", "fr", "fra", "fre"),
    LanguageName("German", "de", "deu", "ger"),
    LanguageName("Greek", "el", "ell", "gre"),
    LanguageName("Hebrew", "he", "heb"),
    LanguageName("Hindi", "hi", "hin"),
    LanguageName("Hungarian", "hu", "hun"),
    LanguageName("Icelandic", "is", "isl", "ice"),
    LanguageName("Indonesian", "id", "ind"),
    LanguageName("Italian", "it", "ita"),
    LanguageName("Japanese", "ja", "jpn"),
    LanguageName("Korean", "ko", "kor"),
    LanguageName("Latvian", "lv", "lav"),
    LanguageName("Lithuanian", "lt", "lit"),
    LanguageName("Malay", "ms", "msa", "may"),
    LanguageName("Norwegian", "no", "nor"),
    LanguageName("Norwegian Bokmål", "nb", "nob"),
    LanguageName("Persian", "fa", "fas", "per"),
    LanguageName("Polish", "pl", "pol"),
    LanguageName("Portuguese", "pt", "por"),
    LanguageName("Romanian", "ro", "ron", "rum"),
    LanguageName("Russian", "ru", "rus"),
    LanguageName("Serbian", "sr", "srp"),
    LanguageName("Slovak", "sk", "slk", "slo"),
    LanguageName("Slovenian", "sl", "slv"),
    LanguageName("Spanish", "es", "spa"),
    LanguageName("Swedish", "sv", "swe"),
    LanguageName("Thai", "th", "tha"),
    LanguageName("Turkish", "tr", "tur"),
    LanguageName("Ukrainian", "uk", "ukr"),
    LanguageName("Vietnamese", "vi", "vie"),
)
