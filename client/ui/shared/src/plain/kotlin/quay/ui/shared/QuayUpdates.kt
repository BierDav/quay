package quay.ui.shared

/** Development builds always run the checkout, without downloading or installing updates. */
object QuayUpdates {
    fun start(directory: String, version: String, withUi: Boolean = true) = Unit

    suspend fun opened() = Unit
}
