package io.github.bierdav.quay

import android.content.Context
import quay.ui.shared.restore.UiStateStorage

/** Each profile's saved UI in SharedPreferences of its own, beside the app's other settings. */
internal class SharedPreferencesUiStateStorage(context: Context) : UiStateStorage {
    private val prefs = context.getSharedPreferences("quay_ui_state", Context.MODE_PRIVATE)

    override fun read(profileId: String): String? = prefs.getString(profileId, null)

    /** Written in the background; Android finishes pending writes before it lets a stopped activity's app go. */
    override fun write(profileId: String, value: String) {
        prefs.edit().putString(profileId, value).apply()
    }
}
