package quay.ui.tv

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import android.graphics.Color as AndroidColor

internal const val SIGN_IN_FOCUS = "sign-in"
private const val SERVER_FOCUS = "server"

/** The browser sign-in the TV is running, and how it reports back. */
data class TvSignIn(
    /** The server's login page while the user signs in, or null before they start. */
    val loginUrl: String?,
    val onStart: (server: String) -> Unit,
    /** Receives the `quay://auth?…` address the server redirects to after signing in. */
    val onCallback: (url: String) -> Unit,
    val onCancel: () -> Unit,
)

@Composable
internal fun TvSignInScreen(server: String, error: String?, signIn: TvSignIn, modifier: Modifier = Modifier) {
    val loginUrl = signIn.loginUrl
    if (loginUrl != null) {
        TvLoginPage(loginUrl, signIn, modifier)
        return
    }
    var address by rememberSaveable(server) { mutableStateOf(server.ifBlank { "https://" }) }
    val focus = remember(server) { TvFocusMemory(if (server.isBlank()) SERVER_FOCUS else SIGN_IN_FOCUS) }
    Row(
        modifier = modifier.fillMaxSize().padding(horizontal = TvSafeHorizontal * 2, vertical = TvSafeVertical * 2),
        horizontalArrangement = Arrangement.spacedBy(64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Quay", style = MaterialTheme.typography.displayMedium)
            Text(
                "Sign in with your Quay account. The server's sign-in page opens here; " +
                    "use the remote to fill it in.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Server", style = MaterialTheme.typography.labelLarge)
            TvTextField(
                value = address,
                onValueChange = { address = it },
                onDone = { signIn.onStart(address) },
                modifier = Modifier.fillMaxWidth().restorableFocus(focus, SERVER_FOCUS),
            )
            if (error != null) {
                Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            Button(
                onClick = { signIn.onStart(address) },
                modifier = Modifier.restorableFocus(focus, SIGN_IN_FOCUS),
            ) { Text("Sign in") }
        }
    }
}

@Composable
private fun TvTextField(
    value: String,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.onSurface),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { onDone() }),
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .background(colors.surfaceVariant, RoundedCornerShape(10.dp))
            .border(
                BorderStroke(if (focused) 3.dp else 1.dp, if (focused) colors.onSurface else colors.border),
                RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
    )
}

/** The server's sign-in page in a WebView; the `quay://auth` redirect at the end finishes sign-in. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun TvLoginPage(url: String, signIn: TvSignIn, modifier: Modifier = Modifier) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    BackHandler {
        val view = webView
        if (view != null && view.canGoBack()) view.goBack() else signIn.onCancel()
    }
    Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        AndroidView(
            factory = { context ->
                WebView(context).apply {
                    setBackgroundColor(AndroidColor.BLACK)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    CookieManager.getInstance().setAcceptCookie(true)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val target = request.url
                            if (target.scheme != "quay") return false
                            signIn.onCallback(target.toString())
                            return true
                        }
                    }
                    loadUrl(url)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    requestFocus()
                    webView = this
                }
            },
            onRelease = { it.destroy() },
            modifier = Modifier.fillMaxSize(),
        )
        Text(
            "Back to cancel",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(
                Alignment.BottomEnd,
            ).padding(end = TvSafeHorizontal, bottom = 12.dp).width(120.dp),
        )
    }
}

@Composable
internal fun TvLoadingScreen(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Quay", style = MaterialTheme.typography.displayMedium)
            Text(
                "Loading…",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
