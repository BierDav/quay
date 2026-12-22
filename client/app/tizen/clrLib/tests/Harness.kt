import System.Runtime.CompilerServices.RuntimeFeature
import System.Runtime.InteropServices.Architecture
import System.Runtime.InteropServices.RuntimeInformation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

private var failures = 0

/** DotKt bugs that make a test fail. A test that names one must fail, so that the name goes when the bug is fixed. */
internal object DotKtBugs {
    /** docs/tizen-dotnet.md: `a ?: b` with two nullable numbers, in core/data's QuayUploadConnector. */
    const val NULLABLE_ELVIS = "nullable-primitive-elvis"

    /** docs/clr-notes.md: SQLDelight's driver can't be called on x64 with a JIT. */
    val X64_TYPESPEC: String? = "x64-typespec-modopt"
        .takeIf { RuntimeFeature.IsDynamicCodeSupported && RuntimeInformation.ProcessArchitecture == Architecture.X64 }
}

/** Runs [body] with a new directory for its files and prints how it went. */
internal fun test(name: String, bug: String? = null, body: suspend (dir: String) -> Unit) {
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
            println("FAIL  $name: passes although it is marked with the DotKt bug $bug")
        }

        bug != null -> println("known $name: $bug (${failure::class.simpleName}: ${failure.message})")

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
