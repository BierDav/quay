package quay.ui.i18n

import android.content.Context

/** Keeps the Android app's language choice in its own SharedPreferences file on this device. */
class SharedPreferencesLanguageStore(context: Context) : LanguagePreferenceStore {
    private val prefs = context.applicationContext.getSharedPreferences("quay_language", Context.MODE_PRIVATE)

    override fun load(): String? = prefs.getString(KEY, null)

    override fun save(tag: String?) {
        val editor = prefs.edit()
        if (tag == null) editor.remove(KEY) else editor.putString(KEY, tag)
        editor.apply()
    }

    private companion object {
        const val KEY = "app_language"
    }
}
