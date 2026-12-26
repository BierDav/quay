import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

private data class Holder(val sizes: Map<String, Long>)

private fun same(a: Any?, b: Any?) = a == b

/** Comparing maps ends a program that ilc 11.0.0 compiled (eng/NativeAot.targets). */
fun mapTests() {
    test("compares maps") { _ ->
        val sizes = mapOf("a" to 1L, "b" to 2L)
        for (other in listOf(mapOf("b" to 2L, "a" to 1L), mutableMapOf("a" to 1L, "b" to 2L))) {
            assertEquals(true, sizes == other)
            assertEquals(true, same(sizes, other))
            assertEquals(sizes.hashCode(), other.hashCode())
            assertEquals(Holder(sizes), Holder(other))
        }
        for (other in listOf(mapOf("a" to 1L), mapOf("a" to 1L, "b" to 3L), mapOf("a" to 1L, "c" to 2L), emptyMap())) {
            assertEquals(false, sizes == other, "$other")
            assertEquals(false, same(sizes, other), "$other")
            assertEquals(false, Holder(sizes) == Holder(other), "$other")
        }
        assertEquals(true, mapOf("a" to "x", "b" to null) == mapOf("a" to "x", "b" to null))
        assertEquals(false, mapOf("a" to "x", "b" to null) == mapOf("a" to "x", "c" to null))
    }

    test("updates a flow that holds a map") { _ ->
        val flow = MutableStateFlow<Map<String, Long>>(emptyMap())
        flow.update { it + ("a" to 1L) }
        val first = flow.value
        flow.update { it + ("a" to 1L) }
        assertEquals(true, first === flow.value, "an equal map changes nothing")
        flow.update { it + ("b" to 2L) }
        flow.update { it + ("a" to 3L) }
        flow.update { it - "b" }
        assertEquals("{a=3}", flow.value.toString())
        assertEquals(false, flow.compareAndSet(mapOf("a" to 1L), emptyMap()))
        assertEquals(true, flow.compareAndSet(mapOf("a" to 3L), emptyMap()))
        assertEquals(0, flow.value.size)
    }
}
