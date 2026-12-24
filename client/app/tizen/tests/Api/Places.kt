package quay.test

/** Code of Quay's that fails. Behind an interface and each its own way, so that a native program keeps the two apart. */
internal interface Place {
    fun fail(): Int
}

/** Two that do so in the same function of Kotlin's library. */
internal val places: List<Place> = listOf(OnePlace(), AnotherPlace())

private class OnePlace : Place {
    override fun fail(): Int = emptyList<Int>().first()
}

private class AnotherPlace : Place {
    override fun fail(): Int = 2 * emptyList<Int>().first() + 1
}
