package quay.ui.i18n

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.intl.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.compose.resources.StringResource
import quay.ui.theme.QuayTheme

/** Where a device keeps its language choice: SharedPreferences, Java preferences or `localStorage`. */
interface LanguagePreferenceStore {
    /** The stored BCP 47 tag, or `null` to follow the system. */
    fun load(): String?

    fun save(tag: String?)
}

/** Keeps the choice in memory only; for previews and tests. */
class InMemoryLanguageStore(private var tag: String? = null) : LanguagePreferenceStore {
    override fun load(): String? = tag

    override fun save(tag: String?) {
        this.tag = tag
    }
}

/** This device's language choice. Apps create one per process and pass it to [QuayLocalization]. */
class LanguageSettings(private val store: LanguagePreferenceStore) {
    private val state = MutableStateFlow(store.load()?.let(LanguageMapping::canonicalTag))

    /** The chosen BCP 47 tag, or `null` while Quay follows the system language. */
    val selectedTag: StateFlow<String?> = state.asStateFlow()

    fun select(tag: String?) {
        val canonical = tag?.let(LanguageMapping::canonicalTag)
        state.value = canonical
        store.save(canonical)
    }
}

/** The language every screen renders in; English until a [QuayLocalization] provides the device's choice. */
val LocalQuayLanguage = staticCompositionLocalOf { LanguageMapping.resolve("en", "en") }

/** The device's language setting, for the Settings screen; `null` outside [QuayLocalization]. */
val LocalLanguageSettings = staticCompositionLocalOf<LanguageSettings?> { null }

/**
 * Applies the device's language to [content]: UI strings through Schmäh ([quayString]), catalog text and API
 * requests through [LocalQuayLanguage]. Wrap each app's root in it, above sign-in, so the choice applies everywhere.
 */
@Composable
fun QuayLocalization(settings: LanguageSettings, content: @Composable () -> Unit) {
    val selected by settings.selectedTag.collectAsState()
    val system = Locale.current.toLanguageTag()
    val language = remember(selected, system) { LanguageMapping.resolve(selected, system) }
    CompositionLocalProvider(LocalQuayLanguage provides language, LocalLanguageSettings provides settings) {
        ProvideTranslations(language.uiTag, content)
    }
}

/** An app window's root: [QuayTheme] in the device's language ([QuayLocalization]). */
@Composable
fun LocalizedQuayTheme(languageSettings: LanguageSettings, content: @Composable () -> Unit) {
    QuayLocalization(languageSettings) { QuayTheme(content = content) }
}

/** Provides Schmäh's published translations for [uiTag] where the platform has its SDK. */
@Composable
internal expect fun ProvideTranslations(uiTag: String, content: @Composable () -> Unit)

/**
 * [resource] in the current [LocalQuayLanguage]: Schmäh's published translation when there is one, otherwise the
 * English text compiled into the app. Positional `%1$s` arguments work as with `stringResource`.
 */
@Composable
expect fun quayString(resource: StringResource, vararg args: Any): String
