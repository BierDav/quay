package quay.ui.shared

import kotlinx.coroutines.CoroutineDispatcher

/** Dispatcher for database and file work: `Dispatchers.IO` where it exists, the browser's event loop otherwise. */
internal expect val IoDispatcher: CoroutineDispatcher
