package quay.ui.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LanguageMappingTest {
    @Test
    fun `explicit choices map to Schmäh, catalog and TMDB languages`() {
        assertEquals(ResolvedLanguage("en", "en", "en-US"), LanguageMapping.resolve("en", "de-DE"))
        assertEquals(ResolvedLanguage("de", "de", "de-DE"), LanguageMapping.resolve("de", "en-US"))
        // Austrian German keeps its region for Schmäh (which falls back to de per key) but reads German catalog
        // text, and asks TMDB for de-DE because TMDB does not fall back from de-AT.
        assertEquals(ResolvedLanguage("de-AT", "de", "de-DE"), LanguageMapping.resolve("de-AT", "en-US"))
    }

    @Test
    fun `following the system uses the platform tag`() {
        assertEquals(ResolvedLanguage("de-CH", "de", "de-DE"), LanguageMapping.resolve(null, "de-CH"))
        assertEquals(ResolvedLanguage("en-GB", "en", "en-US"), LanguageMapping.resolve(null, "en-GB"))
        assertEquals(ResolvedLanguage("de-AT", "de", "de-DE"), LanguageMapping.resolve(null, "de_AT"))
    }

    @Test
    fun `languages the catalog lacks read English catalog text but keep their UI tag`() {
        assertEquals(ResolvedLanguage("fr-FR", "en", "en-US"), LanguageMapping.resolve(null, "fr-FR"))
        assertEquals(ResolvedLanguage("zh-Hant-TW", "en", "en-US"), LanguageMapping.resolve(null, "zh-hant-tw"))
        // Swiss German is its own language (gsw), not a German region.
        assertEquals(ResolvedLanguage("gsw", "en", "en-US"), LanguageMapping.resolve(null, "gsw"))
    }

    @Test
    fun `unknown or malformed tags fall back to English`() {
        assertEquals(ResolvedLanguage("en", "en", "en-US"), LanguageMapping.resolve(null, ""))
        assertEquals(ResolvedLanguage("en", "en", "en-US"), LanguageMapping.resolve(null, "und"))
        // A stored choice that no longer parses follows the system instead.
        assertEquals(ResolvedLanguage("de", "de", "de-DE"), LanguageMapping.resolve("??", "de"))
    }

    @Test
    fun `canonical tags follow RFC 5646 casing without extensions or private use`() {
        assertEquals("de-AT", LanguageMapping.canonicalTag("DE_at"))
        assertEquals("sr-Latn-RS", LanguageMapping.canonicalTag("sr-latn-rs"))
        assertEquals("es-419", LanguageMapping.canonicalTag("es-419"))
        assertEquals("en-US", LanguageMapping.canonicalTag("en-US-u-ca-gregory"))
        assertEquals("de", LanguageMapping.canonicalTag("de-x-formal"))
        assertNull(LanguageMapping.canonicalTag("d"))
        assertNull(LanguageMapping.canonicalTag("de--AT"))
        assertNull(LanguageMapping.canonicalTag("12"))
    }

    @Test
    fun `every offered language is already canonical`() {
        LanguageMapping.offered.forEach { assertEquals(it.tag, LanguageMapping.canonicalTag(it.tag)) }
    }
}
