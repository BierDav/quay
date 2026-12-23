package quay.data.db

import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import quay.data.model.TitleSummary
import quay.data.sync.ProfileSyncStore
import quay.data.withNewStore
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A list scrolled far down keeps showing the titles it shows while a sync changes the library around them. */
class LibraryPagesTest {
    @Test
    fun `titles added before the ones on screen, however many, leave those loaded`() = withLibrary { store, list ->
        list.scrollTo(820)
        assertEquals(old(820), list.idAt(820))
        for ((round, added) in listOf(5, 100, 700).withIndex()) {
            val size = list.size
            val place = list.placeOf(old(820))
            store.add("new-$round", added, day = 2 + round)
            waitUntil { list.size == size + added }
            // The same titles, a screenful either way, now further down. Nothing had to be asked for again.
            assertEquals(
                List(61) { old(790 + it) },
                List(61) { list.idAt(place + added - 30 + it) },
                "after $added more",
            )
        }
    }

    @Test
    fun `the title on screen can go, and the ones around it stay`() = withLibrary { store, list ->
        list.scrollTo(820)
        store.powerSync.execute("DELETE FROM titles WHERE id IN (?, ?)", listOf(old(820), old(3)))
        waitUntil { list.size == 1598 }
        assertEquals(listOf(old(819), old(821)), listOf(list.idAt(818), list.idAt(819)))
    }

    @Test
    fun `a list at its top shows what is added there`() = withLibrary { store, list ->
        list[3]
        store.add("new", 2, day = 2)
        waitUntil { list.size == 1602 }
        assertEquals(listOf("new-0001", "new-0000", old(0)), List(3) { list.idAt(it) })
        assertNull(list.idAt(1500), "loads a part only")
    }

    private fun withLibrary(block: suspend CoroutineScope.(ProfileSyncStore, Titles) -> Unit) = withNewStore { store ->
        store.add("old", 1600, day = 1)
        // As in an app, one thread changes the list and reads it.
        val main = Dispatchers.Default.limitedParallelism(1)
        withContext(main) {
            val list = Titles(main)
            val showing = launch { store.session.database.library().collectLatest { list.collectFrom(it) } }
            waitUntil { list.size == 1600 }
            block(store, list)
            showing.cancel()
        }
    }

    /** What a screen's list does: it asks for a place, and shows what is there once it is loaded. */
    private class Titles(main: CoroutineContext) : PagingDataPresenter<TitleSummary>(main) {
        override suspend fun presentPagingDataEvent(event: PagingDataEvent<TitleSummary>) = Unit

        fun idAt(place: Int): String? = peek(place)?.id?.value

        fun placeOf(id: String): Int = snapshot().indexOfFirst { it?.id?.value == id }

        suspend fun scrollTo(place: Int) {
            waitUntil {
                this[place]
                idAt(place - 30) != null && idAt(place + 30) != null
            }
            assertNotNull(idAt(place))
        }
    }

    /** Adds [count] titles on a [day] in November: the library shows a later day first, and of one day the last ID. */
    private suspend fun ProfileSyncStore.add(name: String, count: Int, day: Int) = powerSync.execute(
        "WITH RECURSIVE n(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM n WHERE i < ? - 1) " +
            "INSERT INTO titles (id, kind, original_title, added_at) " +
            "SELECT printf('%s-%04d', ?, i), 'movie', 'T', ? FROM n",
        listOf(count, name, "2026-11-%02d 12:00:00+00".format(day)),
    )

    /** The ID of the title that is at [place] before any other is added. */
    private fun old(place: Int) = "old-%04d".format(1599 - place)
}

private suspend fun waitUntil(condition: () -> Boolean) = withTimeout(20.seconds) {
    while (!condition()) delay(5.milliseconds)
}
