package quay.ui.i18n

/**
 * A language the user can pick in Settings. [tag] is the canonical BCP 47 tag Schmäh publishes
 * translations under; [nativeName] is how the language names itself, so a reader finds it in any UI language.
 */
data class AppLanguage(val tag: String, val nativeName: String)

/**
 * The single place where Quay translates between its three language vocabularies:
 *
 * - **UI strings** come from Schmäh, keyed by canonical BCP 47 tags (`en`, `de`, `de-AT`, `zh-Hant-TW`). Its SDK
 *   walks the RFC 4647 lookup chain per key (`de-AT` → `de` → English source), so the full tag is passed through.
 * - **Catalog text** ([quay.data.model.LocalizedText]) is stored by Quay's server for exactly two ISO 639-1
 *   languages, `de` and `en`; everything else reads the English text.
 * - **The API's `language` parameter** is forwarded to TMDB, which wants `xx-YY`. TMDB does not fall back from a
 *   regional variant to its parent (`de-AT` returns empty fields where only `de-DE` exists), and the server
 *   only stores `de`/`en` anyway, so it receives the tag matching the catalog language.
 */
object LanguageMapping {
    /** Languages offered in Settings besides following the system. */
    val offered: List<AppLanguage> = listOf(
        AppLanguage("en", "English"),
        AppLanguage("de", "Deutsch"),
        AppLanguage("de-AT", "Deutsch (Österreich)"),
    )

    private const val FALLBACK = "en"
    private val catalogLanguages = setOf("de", "en")
    private val tmdbTags = mapOf("de" to "de-DE", "en" to "en-US")
    private val alnum = Regex("^[A-Za-z0-9]+$")

    /**
     * Resolves the stored choice ([selectedTag], `null` for "follow the system") against the platform's
     * [systemTag] (e.g. `Locale.current.toLanguageTag()`).
     */
    fun resolve(selectedTag: String?, systemTag: String): ResolvedLanguage {
        val ui = selectedTag?.let(::canonicalTag) ?: canonicalTag(systemTag) ?: FALLBACK
        val primary = ui.substringBefore('-')
        val content = primary.takeIf { it in catalogLanguages } ?: FALLBACK
        return ResolvedLanguage(uiTag = ui, contentLanguage = content, tmdbLanguage = tmdbTags.getValue(content))
    }

    /**
     * Canonical BCP 47 base tag (RFC 5646 casing: `de-AT`, `zh-Hant-TW`, `es-419`), or `null` for blank, `und`
     * or malformed input. Accepts `_` separators (`de_AT`, from Java/POSIX) and drops extensions and private
     * use (`en-US-u-ca-gregory` → `en-US`), which Schmäh's delivery protocol does not publish under.
     */
    fun canonicalTag(tag: String): String? {
        val parts = tag.trim().replace('_', '-').split('-')
        if (parts.any { it.isEmpty() || !alnum.matches(it) }) return null
        val language = parts.first().lowercase()
        if (language.length !in 2..3 || !language.all(Char::isLetter) || language == "und") return null
        val subtags = mutableListOf(language)
        for (part in parts.drop(1)) {
            if (part.length == 1) break // singleton: an extension (-u-, -t-) or private use (-x-) follows
            subtags += when {
                part.length == 4 && part.all(Char::isLetter) -> part.lowercase().replaceFirstChar(Char::uppercase)
                part.length == 2 && part.all(Char::isLetter) -> part.uppercase()
                else -> part.lowercase()
            }
        }
        return subtags.joinToString("-")
    }
}

/**
 * The language a screen renders in.
 *
 * @property uiTag BCP 47 tag for Schmäh's UI strings, e.g. `de-AT`.
 * @property contentLanguage the [quay.data.model.LocalizedText] key, `de` or `en`.
 * @property tmdbLanguage the `language` the API forwards to TMDB, `de-DE` or `en-US`.
 */
data class ResolvedLanguage(val uiTag: String, val contentLanguage: String, val tmdbLanguage: String)
