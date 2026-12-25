/** As much of java.util as Quay's data tests use. */
package java.util

import java.util.concurrent.synchronized

object Collections {
    fun <T> synchronizedList(items: MutableList<T>): MutableList<T> = SynchronizedList(items)

    fun <T> synchronizedSet(items: MutableSet<T>): MutableSet<T> = SynchronizedSet(items)
}

private class SynchronizedList<T>(private val items: MutableList<T>) : AbstractMutableList<T>() {
    override val size: Int get() = synchronized(items) { items.size }
    override fun get(index: Int): T = synchronized(items) { items[index] }
    override fun set(index: Int, element: T): T = synchronized(items) { items.set(index, element) }
    override fun removeAt(index: Int): T = synchronized(items) { items.removeAt(index) }
    override fun add(index: Int, element: T) {
        synchronized(items) { items.add(index, element) }
    }
    override fun add(element: T): Boolean = synchronized(items) { items.add(element) }
}

private class SynchronizedSet<T>(private val items: MutableSet<T>) : AbstractMutableSet<T>() {
    override val size: Int get() = synchronized(items) { items.size }
    override fun add(element: T): Boolean = synchronized(items) { items.add(element) }
    override fun remove(element: T): Boolean = synchronized(items) { items.remove(element) }
    override fun contains(element: T): Boolean = synchronized(items) { element in items }

    /** Over what is in it now. */
    override fun iterator(): MutableIterator<T> = synchronized(items) { items.toMutableSet().iterator() }
}
