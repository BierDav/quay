/** kotlinx-coroutines-test's runTest for tests that never wait: here time isn't skipped. */
package kotlinx.coroutines.test

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking

fun runTest(testBody: suspend CoroutineScope.() -> Unit) = runBlocking { testBody() }
