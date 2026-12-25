/** As much of java.util.concurrent as Quay's data tests use. */
package java.util.concurrent

import kotlin.concurrent.Volatile

inline fun <T> synchronized(lock: Any, block: () -> T): T {
    System.Threading.Monitor.Enter(lock)
    try {
        return block()
    } finally {
        System.Threading.Monitor.Exit(lock)
    }
}

class AtomicInteger {
    private var value = 0
    fun get() = synchronized(this) { value }
    fun incrementAndGet() = synchronized(this) { ++value }
    fun decrementAndGet() = synchronized(this) { --value }
    fun getAndIncrement() = synchronized(this) { value++ }
}

class AtomicReference<T>(private var value: T) {
    fun get(): T = synchronized(this) { value }
    fun set(new: T) {
        synchronized(this) { value = new }
    }
}

class ConcurrentLinkedQueue<T> {
    private val items = mutableListOf<T>()
    operator fun plusAssign(item: T) {
        synchronized(this) { items.add(item) }
    }
    fun toList(): List<T> = synchronized(this) { items.toList() }
}

class ConcurrentHashMap<K, V> {
    private val items = mutableMapOf<K, V>()
    operator fun get(key: K): V? = synchronized(this) { items[key] }
    operator fun set(key: K, value: V) {
        synchronized(this) { items[key] = value }
    }
    fun getOrPut(key: K, value: () -> V): V = synchronized(this) { items.getOrPut(key, value) }
    fun remove(key: K) {
        synchronized(this) { items.remove(key) }
    }
    fun clear() = synchronized(this) { items.clear() }
    fun filterKeys(predicate: (K) -> Boolean): Map<K, V> = synchronized(this) { items.filterKeys(predicate) }
}

class CopyOnWriteArrayList<T> : AbstractList<T>() {
    @Volatile
    private var items = listOf<T>()
    override val size: Int get() = items.size
    override fun get(index: Int): T = items[index]
    fun add(item: T): Boolean {
        synchronized(this) { items = items + listOf(item) }
        return true
    }
    operator fun plusAssign(item: T) {
        add(item)
    }
}

enum class TimeUnit(val milliseconds: Int) { SECONDS(1000) }

class CountDownLatch(count: Int) {
    private val event = System.Threading.CountdownEvent(count)
    fun countDown() {
        event.Signal()
    }
    fun await(timeout: Int, unit: TimeUnit): Boolean = event.Wait(timeout * unit.milliseconds)
}
