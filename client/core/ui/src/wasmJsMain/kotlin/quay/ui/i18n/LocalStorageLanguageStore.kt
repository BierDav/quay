package quay.ui.i18n

/** Keeps the browser's language choice in `localStorage`; it is per browser profile, like a device. */
class LocalStorageLanguageStore : LanguagePreferenceStore {
    override fun load(): String? = runCatching { storageGet(KEY) }.getOrNull()

    override fun save(tag: String?) {
        runCatching { if (tag == null) storageRemove(KEY) else storageSet(KEY, tag) }
    }

    private companion object {
        const val KEY = "quay.appLanguage"
    }
}

private fun storageGet(key: String): String? = js("window.localStorage.getItem(key)")

private fun storageSet(key: String, value: String): Unit = js("window.localStorage.setItem(key, value)")

private fun storageRemove(key: String): Unit = js("window.localStorage.removeItem(key)")
