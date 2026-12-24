import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

private var failures = 0

/** Only tests whose name contains this run, when it is set. */
private val only: String? = System.Environment.GetEnvironmentVariable("QUAY_TEST")

/** Runs [body] with a new directory for its files and prints how it went. */
internal fun test(name: String, body: suspend (dir: String) -> Unit) = run(name) {
    val dir = System.IO.Directory.CreateTempSubdirectory("quay-clr-").FullName
    try {
        runBlocking { withTimeout(30.seconds) { body(dir) } }
    } finally {
        System.IO.Directory.Delete(dir, true)
    }
}

/** Runs one of core/data's own tests, which waits for its result itself. One that never ends fails, and the next ones still run. */
internal fun quayTest(name: String, body: () -> Unit) = run(name) {
    var failure: Throwable? = null
    val thread = System.Threading.Thread(
        System.Threading.ThreadStart {
            try {
                body()
            } catch (e: Throwable) {
                failure = e
            }
        },
    )
    thread.IsBackground = true
    thread.Start()
    if (!thread.Join(QUAY_TEST_MILLIS)) throw AssertionError("Still runs after $QUAY_TEST_MILLIS ms")
    failure?.let { throw it }
}

/** Long, for a TV's processor under QEMU. */
private const val QUAY_TEST_MILLIS = 1_200_000

private fun run(name: String, body: () -> Unit) {
    if (only != null && !name.contains(only)) return
    try {
        body()
        println("ok    $name")
    } catch (e: Throwable) {
        failures++
        println("FAIL  $name\n${e.stackTraceToString()}")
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

internal fun finish() {
    println(if (failures == 0) "All passed" else "$failures failed")
    System.Environment.Exit(if (failures == 0) 0 else 1)
}
