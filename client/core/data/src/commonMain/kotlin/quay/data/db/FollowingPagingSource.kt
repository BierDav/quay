package quay.data.db

import androidx.paging.PagingSource
import androidx.paging.PagingState

/**
 * [rows], loaded again around the item a list showed last rather than around its place. A sync can put any number of
 * rows before that item. Loaded around the old place, the rows on screen would be others or not there yet, so the list
 * would lose its place and a TV its focus.
 *
 * @param placeOf how many rows come before an item now, null if it is gone.
 */
internal class FollowingPagingSource<T : Any>(
    private val rows: PagingSource<Int, T>,
    private val placeOf: suspend (T) -> Int?,
) : PagingSource<Int, T>() {
    private var followed: IndexedValue<T>? = null

    override val jumpingSupported: Boolean get() = rows.jumpingSupported

    init {
        rows.registerInvalidatedCallback(::invalidate)
        registerInvalidatedCallback(rows::invalidate)
    }

    /** The place the list showed last; [load] finds out where what was there is now. */
    override fun getRefreshKey(state: PagingState<Int, T>): Int? {
        val anchor = state.anchorPosition ?: return null
        followed = state.loadedNear(anchor)
        return anchor
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> {
        val anchor = params.key
        if (params !is LoadParams.Refresh || anchor == null) return rows.load(params)
        // [rows] reports a database that can't be read, just below.
        val moved = followed?.let { (index, item) -> runCatching { placeOf(item) }.getOrNull()?.minus(index) } ?: 0
        val first = (anchor + moved - params.loadSize / 2).coerceAtLeast(0)
        return rows.load(LoadParams.Refresh(first, params.loadSize, params.placeholdersEnabled))
    }
}

/** The loaded item closest to the place [anchor], with its place. */
private fun <T : Any> PagingState<Int, T>.loadedNear(anchor: Int): IndexedValue<T>? {
    val first = pages.firstOrNull()?.itemsBefore ?: return null
    val items = pages.flatMap { it.data }
    if (items.isEmpty()) return null
    val index = (anchor - first).coerceIn(items.indices)
    return IndexedValue(first + index, items[index])
}
