package quay.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import com.powersync.DatabaseDriverFactory
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.window.material.MaterialDecoratedWindow
import dev.nucleusframework.window.material.MaterialTitleBar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.di.ActiveProfileHost
import quay.data.di.parseBootstrapSession
import quay.ui.shared.QuayApp
import quay.ui.shared.home.HomeViewModel
import quay.ui.theme.QuayTheme
import java.util.concurrent.atomic.AtomicBoolean

fun main(args: Array<String>) = nucleusApplication(args = args) {
    val windowState = rememberWindowState(size = DpSize(1280.dp, 800.dp))
    val driverFactory = remember { DatabaseDriverFactory() }
    val hostScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    val shutdownScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    val closing = remember { AtomicBoolean(false) }
    val profileHost = remember(hostScope) {
        ActiveProfileHost(scope = hostScope)
    }

    LaunchedEffect(profileHost) {
        withContext(Dispatchers.IO) {
            val bootstrapSession = parseBootstrapSession { key -> System.getenv(key) }
            profileHost.openOrConnect(
                connectionFactory = driverFactory,
                session = bootstrapSession,
            )
        }
    }

    QuayTheme {
        MaterialDecoratedWindow(
            onCloseRequest = {
                if (closing.compareAndSet(false, true)) {
                    shutdownScope.launch {
                        try {
                            profileHost.close()
                        } finally {
                            withContext(Dispatchers.Main) {
                                exitApplication()
                            }
                            shutdownScope.cancel()
                        }
                    }
                }
            },
            state = windowState,
            title = "Quay",
            minimumSize = DpSize(960.dp, 600.dp),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                MaterialTitleBar {
                    Text(
                        text = "Quay",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                val viewModel = remember(profileHost) {
                    HomeViewModel(profileHost.libraryRepository)
                }
                QuayApp(
                    homeViewModel = viewModel,
                    modifier = Modifier.weight(1f),
                    applyTheme = false,
                )
            }
        }
    }
}
