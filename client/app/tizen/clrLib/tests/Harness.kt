import System.Runtime.CompilerServices.RuntimeFeature
import System.Runtime.InteropServices.Architecture
import System.Runtime.InteropServices.RuntimeInformation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

private var failures = 0

/** A DotKt bug. A test marked with one must fail with [error] in its message, so that the mark goes when the bug is fixed. */
internal class DotKtBug(val name: String, val error: String)

internal object DotKtBugs {
    /** docs/clr-notes.md: SQLDelight's driver can't be called on x64 with a JIT. */
    val X64_TYPESPEC: DotKtBug? = DotKtBug("x64-typespec-modopt", "Could not load TypeSpec")
        .takeIf { RuntimeFeature.IsDynamicCodeSupported && RuntimeInformation.ProcessArchitecture == Architecture.X64 }
}

/** Only tests whose name contains this run, when it is set. */
private val only: String? = System.Environment.GetEnvironmentVariable("QUAY_TEST")

/** Runs [body] with a new directory for its files and prints how it went. */
internal fun test(name: String, bug: DotKtBug? = null, body: suspend (dir: String) -> Unit) {
    if (only != null && !name.contains(only)) return
    val dir = System.IO.Directory.CreateTempSubdirectory("quay-clr-").FullName
    val failure = try {
        runBlocking { withTimeout(30.seconds) { body(dir) } }
        null
    } catch (e: Throwable) {
        e
    } finally {
        System.IO.Directory.Delete(dir, true)
    }
    when {
        failure == null && bug == null -> println("ok    $name")

        failure == null -> {
            failures++
            println("FAIL  $name: passes although it is marked with the DotKt bug ${bug?.name}")
        }

        bug != null && failure.toString().contains(bug.error) -> println("known $name: ${bug.name} ($failure)")

        else -> {
            failures++
            println("FAIL  $name\n${failure.stackTraceToString()}")
        }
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
