package quay.data.model

/**
 * Standardized outcome wrapper for online-only RPC calls so ViewModels and UI never
 * catch raw Ktor or serialization exceptions.
 */
sealed interface DataResult<out T> {
    data class Success<T>(val value: T) : DataResult<T>
    data class Failure(val error: QuayError) : DataResult<Nothing>
}

sealed interface QuayError {
    data object Offline : QuayError
    data object Unauthorized : QuayError
    data object NotFound : QuayError
    data class Conflict(val detail: String?) : QuayError
    data class Problem(val status: Int, val title: String, val detail: String?) : QuayError
    data class Unexpected(val cause: Throwable) : QuayError
}
