package io.github.bierdav.quay

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SignInProgress() {
    Surface(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
    }
}

@Composable
internal fun PhoneSignIn(state: PhoneAuthState.SignedOut, begin: suspend (String) -> Unit) {
    var server by rememberSaveable { mutableStateOf(state.server) }
    var busy by remember { mutableStateOf(false) }
    var launchError by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
        ) {
            Image(
                painterResource(R.drawable.quay_mark),
                contentDescription = null,
                modifier = Modifier.size(56.dp),
            )
            Text("Sign in to Quay", style = MaterialTheme.typography.headlineMedium)
            OutlinedTextField(
                value = server,
                onValueChange = { server = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Server address") },
                placeholder = { Text("https://") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            val error = launchError ?: state.error
            if (error != null) {
                Text(error, color = MaterialTheme.colorScheme.error)
            }
            Button(
                enabled = server.isNotBlank() && !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        launchError = null
                        try {
                            begin(server)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            launchError = "Could not open sign-in."
                        } finally {
                            busy = false
                        }
                    }
                },
            ) {
                Text("Continue to sign in")
            }
        }
    }
}

@Composable
internal fun PhoneAccount(state: PhoneAuthState.SignedIn, auth: PhoneAuth, signOut: () -> Unit) {
    val sync by state.store.powerSync.currentStatus.asFlow().collectAsStateWithLifecycle(
        initialValue = state.store.powerSync.currentStatus,
    )
    Column(
        modifier = Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(state.name, style = MaterialTheme.typography.headlineSmall)
        Text(
            when {
                sync.connected && sync.hasSynced == true -> "Library synced"
                sync.connected -> "Syncing library"
                sync.hasSynced == true -> "Offline · showing your saved library"
                else -> "Connecting to library"
            },
        )
        WatchSyncAccount(auth)
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = signOut) { Text("Sign out") }
    }
}
