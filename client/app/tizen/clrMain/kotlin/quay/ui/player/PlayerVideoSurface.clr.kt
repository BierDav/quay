package quay.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import dev.nucleusframework.mediaplayer.VideoPlayerState

// The Tizen player draws video on its own hardware plane under the GL window; Compose leaves the video's area
// transparent (a hole) and keeps drawing the subtitles itself, over the HUD.
internal actual val playerOwnsSubtitles: Boolean get() = true

@Suppress("UnusedParameter") // TODO(tizen-host): ask the Tizen player to place its video plane at this box's bounds.
@Composable
internal actual fun PlayerVideoSurface(player: VideoPlayerState, contentScale: ContentScale, modifier: Modifier) {
    Box(modifier)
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
