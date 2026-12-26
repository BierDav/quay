package co.touchlab.stately.concurrency

import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.locks.SynchronizedObject
import io.ktor.utils.io.locks.synchronized
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// What PowerSync uses of Stately, Touchlab's library for threads, over what PowerSync itself uses elsewhere for the same.

@OptIn(ExperimentalAtomicApi::class)
class AtomicBoolean(value: Boolean) {
    private val state = AtomicInt(if (value) 1 else 0)

    var value: Boolean
        get() = state.load() != 0
        set(value) = state.store(if (value) 1 else 0)

    fun compareAndSet(expected: Boolean, new: Boolean): Boolean =
        state.compareAndSet(if (expected) 1 else 0, if (new) 1 else 0)
}

@OptIn(InternalAPI::class)
open class Synchronizable : SynchronizedObject()

@OptIn(InternalAPI::class)
fun <R> Synchronizable.synchronize(block: () -> R): R = synchronized(this, block)
