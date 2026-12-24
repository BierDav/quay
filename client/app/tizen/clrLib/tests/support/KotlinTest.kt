/** As much of kotlin.test, which DotKt has not, as Quay's data tests use. eng/adapt-tests.py lists the functions marked with [Test]. */
@file:OptIn(kotlin.contracts.ExperimentalContracts::class)

package kotlin.test

import kotlin.contracts.contract

@Target(AnnotationTarget.FUNCTION)
annotation class Test

@Target(AnnotationTarget.FUNCTION)
annotation class AfterTest

fun assertContentEquals(expected: ByteArray?, actual: ByteArray?, message: String? = null) {
    if (!expected.contentEquals(actual)) fail(message, "Expected <${expected?.toList()}>, actual <${actual?.toList()}>.")
}

private fun fail(message: String?, what: String): Nothing = throw AssertionError(if (message == null) what else "$message. $what")

fun assertTrue(actual: Boolean, message: String? = null) {
    contract { returns() implies actual }
    if (!actual) fail(message, "Expected value to be true.")
}

fun assertFalse(actual: Boolean, message: String? = null) {
    contract { returns() implies (!actual) }
    if (actual) fail(message, "Expected value to be false.")
}

fun <T> assertEquals(expected: T, actual: T, message: String? = null) {
    if (expected != actual) fail(message, "Expected <$expected>, actual <$actual>.")
}

fun assertEquals(expected: Float, actual: Float, absoluteTolerance: Float) {
    if (!(kotlin.math.abs(expected - actual) <= absoluteTolerance)) fail(null, "Expected <$expected>, actual <$actual>.")
}

fun <T> assertNotEquals(illegal: T, actual: T, message: String? = null) {
    if (illegal == actual) fail(message, "Illegal value: <$actual>.")
}

fun <T> assertSame(expected: T, actual: T, message: String? = null) {
    if (expected !== actual) fail(message, "Expected <$expected>, actual <$actual> is not the same.")
}

fun <T> assertNotSame(illegal: T, actual: T, message: String? = null) {
    if (illegal === actual) fail(message, "Expected not the same as <$actual>.")
}

fun <T : Any> assertNotNull(actual: T?, message: String? = null): T {
    contract { returns() implies (actual != null) }
    return actual ?: fail(message, "Expected value to be not null.")
}

fun assertNull(actual: Any?, message: String? = null) {
    if (actual != null) fail(message, "Expected value to be null, but was <$actual>.")
}

@PublishedApi
internal fun noFailure(type: String, message: String?): Nothing = fail(message, "Expected $type, but nothing was thrown.")

@PublishedApi
internal fun otherFailure(type: String, message: String?, caught: Throwable): Nothing =
    throw AssertionError((if (message == null) "" else "$message. ") + "Expected $type, but was $caught", caught)

inline fun assertFails(block: () -> Unit): Throwable {
    try {
        block()
    } catch (e: Throwable) {
        return e
    }
    noFailure("an exception", null)
}

inline fun <reified T : Throwable> assertFailsWith(message: String? = null, block: () -> Unit): T {
    val type = T::class.toString()
    var caught: Throwable? = null
    try {
        block()
    } catch (e: Throwable) {
        caught = e
    }
    if (caught == null) noFailure(type, message)
    if (caught is T) return caught
    otherFailure(type, message, caught)
}
