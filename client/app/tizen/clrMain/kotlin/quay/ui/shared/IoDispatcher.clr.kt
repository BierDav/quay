package quay.ui.shared

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

// DotKtX.Coroutines runs Default on the .NET thread pool, which blocking I/O may use as well.
actual val IoDispatcher: CoroutineDispatcher = Dispatchers.Default
