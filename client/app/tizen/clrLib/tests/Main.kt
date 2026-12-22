import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

private var failures = 0

/** Runs [body] with a new directory for its databases and prints how it went. */
internal fun test(name: String, body: suspend (dir: String) -> Unit) {
    val dir = System.IO.Directory.CreateTempSubdirectory("quay-clr-").FullName
    try {
        runBlocking { withTimeout(30.seconds) { body(dir) } }
        println("ok    $name")
    } catch (e: Throwable) {
        failures++
        println("FAIL  $name\n${e.stackTraceToString()}")
    } finally {
        System.IO.Directory.Delete(dir, true)
    }
}

internal fun <T> assertEquals(expected: T, actual: T, what: String = "") {
    if (expected != actual) throw AssertionError("$what: expected <$expected> but was <$actual>")
}

internal inline fun assertFails(body: () -> Unit): Throwable {
    try {
        body()
    } catch (e: Throwable) {
        return e
    }
    throw AssertionError("Expected a failure")
}

fun main() {
    sqlDelightTests()
    powerSyncTests()
    serializationTests()
    println(if (failures == 0) "All passed" else "$failures failed")
    System.Environment.Exit(if (failures == 0) 0 else 1)
}
