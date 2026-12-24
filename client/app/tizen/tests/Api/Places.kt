package quay.test

/** Two places of Quay's that fail in the same function of Kotlin's library. */
internal fun oneEmptyList(): Int = emptyList<Int>().first()

internal fun anotherEmptyList(): Int = emptyList<Int>().first()
