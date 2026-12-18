@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.UiStateStorage
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

/** Each profile's saved UI in the browser's `localStorage`, under a key of its own. */
internal class LocalStorageUiStateStorage : UiStateStorage {
    override fun read(profileId: String): String? = localGet(key(profileId))

    override fun write(profileId: String, value: String) = localSet(key(profileId), value)

    private fun key(profileId: String) = "quay.ui-state.$profileId"
}

/**
 * Saves [keeper] as the page goes away or out of sight: a reload, closing the tab, or switching to another, after
 * which the browser may discard the page without another word.
 */
@Composable
internal fun SaveUiStateOnPageHide(keeper: UiStateKeeper) {
    DisposableEffect(keeper) {
        val listener = addPageHideListener { keeper.save() }
        onDispose { removePageHideListener(listener) }
    }
}

@Suppress("UnusedParameter") // read by the JavaScript body
private fun addPageHideListener(onHide: () -> Unit): JsAny = js(
    """(function () {
        var listener = function (event) {
            if (event.type === 'pagehide' || document.visibilityState === 'hidden') onHide();
        };
        window.addEventListener('pagehide', listener);
        document.addEventListener('visibilitychange', listener);
        return listener;
    })()""",
)

@Suppress("UnusedParameter") // read by the JavaScript body
private fun removePageHideListener(listener: JsAny): Unit = js(
    """{
        window.removeEventListener('pagehide', listener);
        document.removeEventListener('visibilitychange', listener);
    }""",
)
