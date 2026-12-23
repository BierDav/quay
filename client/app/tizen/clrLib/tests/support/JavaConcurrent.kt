/** As much of java.util.concurrent as Quay's data tests use. */
package java.util.concurrent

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

/** Not a list as Java's is: compare [toList]. */
class CopyOnWriteArrayList<T> {
    private val items = mutableListOf<T>()
    operator fun plusAssign(item: T) {
        synchronized(this) { items.add(item) }
    }
    fun toList(): List<T> = synchronized(this) { items.toList() }
}

enum class TimeUnit(val milliseconds: Int) { SECONDS(1000) }

class CountDownLatch(count: Int) {
    private val event = System.Threading.CountdownEvent(count)
    fun countDown() {
        event.Signal()
    }
    fun await(timeout: Int, unit: TimeUnit): Boolean = event.Wait(timeout * unit.milliseconds)
}
