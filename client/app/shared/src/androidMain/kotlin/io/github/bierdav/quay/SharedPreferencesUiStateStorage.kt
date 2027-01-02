package io.github.bierdav.quay

import android.content.Context
import quay.ui.shared.restore.UiStateStorage

/** Each profile's saved UI in SharedPreferences of its own, beside the app's other settings. */
internal class SharedPreferencesUiStateStorage(context: Context) : UiStateStorage {
    private val prefs = context.getSharedPreferences("quay_ui_state", Context.MODE_PRIVATE)

    private val written = mutableMapOf<String, Long>()

    override fun read(key: String): String? = prefs.getString(key, null)

    /**
     * Written in the background; Android finishes pending writes before it lets a stopped activity's app go. Writes
     * reach SharedPreferences in the order of their sequence, so a late one never replaces a newer one.
     */
    override fun write(key: String, value: String, sequence: Long) {
        synchronized(written) {
            if (sequence <= (written[key] ?: Long.MIN_VALUE)) return
            written[key] = sequence
            prefs.edit().putString(key, value).apply()
        }
    }
}
