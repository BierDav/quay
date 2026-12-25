package quay.tizen

import androidx.paging.PagingData
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import quay.data.model.TitleDetail
import quay.data.model.TitleId
import quay.data.model.TitleSummary
import quay.data.repository.LibraryRepository

/**
 * [library] for a view model. Those collect in a scope of their own, whose errors kotlinx.coroutines only prints. So they are told to the
 * handler of [scope] here, and then go on as before.
 */
class ReportingLibrary(private val library: LibraryRepository, private val scope: CoroutineScope) : LibraryRepository {
    override fun watchLibrary(): Flow<PagingData<TitleSummary>> = library.watchLibrary().reporting()

    override fun watchNewest(limit: Int): Flow<List<TitleSummary>> = library.watchNewest(limit).reporting()

    override fun watchTitle(titleId: TitleId): Flow<TitleDetail?> = library.watchTitle(titleId).reporting()

    private fun <T> Flow<T>.reporting(): Flow<T> = catch { error ->
        scope.coroutineContext[CoroutineExceptionHandler]?.handleException(scope.coroutineContext, error)
        throw error
    }
}
