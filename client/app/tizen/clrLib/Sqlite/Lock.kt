package quay.sqlite

import System.Threading.Monitor

/** A lock for code that can't suspend; DotKt's standard library has no `synchronized`. */
internal class Lock

internal inline fun <T> locked(lock: Lock, block: () -> T): T {
    Monitor.Enter(lock)
    // Not `try { return ... }`, for the same reason as in SqliteSession.prepare.
    val result = try {
        block()
    } finally {
        Monitor.Exit(lock)
    }
    return result
}
