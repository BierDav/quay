package app.cash.sqldelight.internal

// SQLDelight checks with this that a transaction is only used by the code that opened it. Suspending transactions
// resume on any thread of the .NET pool, so, as in the browser, there is no thread to confine them to.
internal actual fun currentThreadId(): Long = 0
