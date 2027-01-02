package io.github.bierdav.quay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import kotlinx.coroutines.launch

/**
 * The server's sign-in page on a TV, which has no browser for Custom Tabs. A plain WebView (outside Compose, so it
 * composites reliably) shows the page; the remote's D-pad moves between its fields. The `quay://auth` redirect at
 * the end is caught here and finishes sign-in through [PhoneAuth], like the phone's deep link does.
 */
class TvLoginActivity : ComponentActivity() {
    private var webView: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL)
        if (url == null) {
            finish()
            return
        }
        val view = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            CookieManager.getInstance().setAcceptCookie(true)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (request.url.scheme != "quay") return false
                    finishSignIn(request.url)
                    return true
                }
            }
        }
        webView = view
        setContentView(view)
        if (savedInstanceState?.let(view::restoreState) == null) view.loadUrl(url)
        view.requestFocus()
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (view.canGoBack()) view.goBack() else finish()
                }
            },
        )
    }

    /**
     * WebView scrolls on D-pad up/down instead of moving between fields, so up and down become Shift+Tab and Tab:
     * the remote then walks through the form's fields and buttons in order, and OK presses the focused one.
     */
    // Activity.dispatchKeyEvent is public API; lint trips on the @RestrictTo
    // copy in androidx.core (a known false positive).
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val shift = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> false
            KeyEvent.KEYCODE_DPAD_UP -> true
            else -> return super.dispatchKeyEvent(event)
        }
        val tab = KeyEvent(
            event.downTime,
            event.eventTime,
            event.action,
            KeyEvent.KEYCODE_TAB,
            event.repeatCount,
            if (shift) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0,
        )
        return super.dispatchKeyEvent(tab)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView?.saveState(outState)
    }

    override fun onDestroy() {
        webView?.destroy()
        webView = null
        super.onDestroy()
    }

    private fun finishSignIn(callback: Uri) {
        val app = application as QuayApplication
        app.appScope.launch { app.phoneAuth.finishSignIn(callback) }
        finish()
    }

    internal companion object {
        private const val EXTRA_URL = "url"

        fun intent(context: Context, url: Uri): Intent =
            Intent(context, TvLoginActivity::class.java).putExtra(EXTRA_URL, url.toString())
    }
}
