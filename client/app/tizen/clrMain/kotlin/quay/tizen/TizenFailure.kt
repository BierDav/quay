package quay.tizen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import quay.ui.i18n.InMemoryLanguageStore
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalizedQuayTheme

/**
 * Tells [onFailure] what ended the composition this is in. An exception in an effect stops all of Compose: the last picture
 * stays and no key does anything. kotlinx.coroutines only prints it, which nobody sees on a TV. On any thread.
 */
@Composable
fun ReportFailure(onFailure: (Throwable) -> Unit) {
    val scope = rememberCoroutineScope()
    remember(scope) {
        // The composition's own end cancels this job without a cause.
        scope.coroutineContext[Job]?.invokeOnCompletion { end ->
            var cause = end
            while (cause is CancellationException) cause = cause.cause
            if (cause != null) onFailure(cause)
        }
    }
}

/** What shows in place of Quay once an error has ended it. Back leaves the app, like "Leave". [problem] is for whoever repairs it. */
@Composable
fun FailurePage(tizen: QuayTizenRemote, problem: String, again: () -> Unit) {
    LocalizedQuayTheme(remember { LanguageSettings(InMemoryLanguageStore()) }) {
        TvHost(tizen) {
            val first = remember { FocusRequester() }
            LaunchedEffect(Unit) { first.requestFocus() }
            Surface(Modifier.fillMaxSize()) {
                Column(
                    Modifier.padding(horizontal = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("Something went wrong", style = MaterialTheme.typography.headlineMedium)
                    Text("An error stopped Quay. Opening it again starts at Home.", style = MaterialTheme.typography.bodyLarge)
                    Text(problem, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Button(onClick = again, modifier = Modifier.focusRequester(first)) { Text("Open Quay again") }
                        OutlinedButton(onClick = tizen::exit) { Text("Leave") }
                    }
                }
            }
        }
    }
}
