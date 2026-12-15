package quay.ui.i18n

import java.util.prefs.Preferences

/** Keeps the desktop app's language choice in Java preferences, next to its other per-device settings. */
class PreferencesLanguageStore(private val prefs: Preferences) : LanguagePreferenceStore {
    override fun load(): String? = prefs.get(KEY, null)

    override fun save(tag: String?) {
        if (tag == null) prefs.remove(KEY) else prefs.put(KEY, tag)
    }

    private companion object {
        const val KEY = "app_language"
    }
}
