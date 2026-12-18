@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.UiStateStorage
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

/**
 * Each profile's saved UI in the browser's `localStorage`, under a key of its own. The page has one thread, so
 * writes land in the order they are made; a late, older one is still dropped.
 */
internal class LocalStorageUiStateStorage : UiStateStorage {
    private val written = mutableMapOf<String, Long>()

    override fun read(key: String): String? = localGet(storageKey(key))

    override fun write(key: String, value: String, sequence: Long) {
        if (sequence <= (written[key] ?: Long.MIN_VALUE)) return
        localSet(storageKey(key), value)
        written[key] = sequence
    }

    private fun storageKey(key: String) = "quay.ui-state.$key"
}

/**
 * Saves [keeper] with the time the page went away or out of sight: a reload or closing the tab ends it, and stays
 * as saved until the page shows again (from the browser's back-forward cache); switching to another tab only notes
 * the time, as the browser may discard the page from there without another word, or show it again. Shown again
 * either way, the page saves without that time.
 */
@Composable
internal fun SaveUiStateOnPageHide(keeper: UiStateKeeper) {
    DisposableEffect(keeper) {
        val listener = addPageHideListener(
            onHide = keeper::saveExit,
            onPageHide = keeper::saveAndFreeze,
            onPageShow = keeper::thaw,
        )
        onDispose { removePageHideListener(listener) }
    }
}

@Suppress("UnusedParameter") // read by the JavaScript body
private fun addPageHideListener(onHide: () -> Unit, onPageHide: () -> Unit, onPageShow: () -> Unit): JsAny = js(
    """(function () {
        var listener = function (event) {
            if (event.type === 'pagehide') onPageHide();
            else if (event.type === 'pageshow') onPageShow();
            else if (document.visibilityState === 'hidden') onHide();
            else onPageShow();
        };
        window.addEventListener('pagehide', listener);
        window.addEventListener('pageshow', listener);
        document.addEventListener('visibilitychange', listener);
        return listener;
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun removePageHideListener(listener: JsAny): Unit = js(
    """{
        window.removeEventListener('pagehide', listener);
        window.removeEventListener('pageshow', listener);
        document.removeEventListener('visibilitychange', listener);
    }""",
)
