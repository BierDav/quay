package quay.ui.shared.screens

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TitlePreferenceWriterTest {
    /** The synced row, which lags behind: it still shows the title as it was before both actions. */
    private val stale = TitlePreference(watchlisted = false, watched = false, rating = 1)

    @Test
    fun `two quick actions keep both changes while sync lags behind`() = runTest {
        val puts = mutableListOf<TitlePreference>()
        val firstAnswered = CompletableDeferred<Unit>()
        val writer = TitlePreferenceWriter { _, preference ->
            puts += preference
            if (puts.size == 1) firstAnswered.await()
            preference
        }

        launch { writer.update("t", synced = { stale }) { it.copy(watchlisted = true) } }
        launch { writer.update("t", synced = { stale }) { it.copy(watched = true) } }
        advanceUntilIdle()
        // The second write waits for the first instead of starting from the stale row beside it.
        assertEquals(listOf(TitlePreference(watchlisted = true, rating = 1)), puts)

        firstAnswered.complete(Unit)
        advanceUntilIdle()
        assertEquals(TitlePreference(watchlisted = true, watched = true, rating = 1), puts.last())
        assertEquals(TitlePreference(watchlisted = true, watched = true, rating = 1), writer.current("t", stale))
    }

    @Test
    fun `sync catching up hands the title back to the synced row`() = runTest {
        val writer = TitlePreferenceWriter { _, preference -> preference }
        writer.update("t", synced = { stale }) { it.copy(watchlisted = true) }
        val synced = TitlePreference(watchlisted = true, rating = 1)
        writer.reconcile(mapOf("t" to synced))
        // Another device's later change now shows, instead of the write this one remembered.
        val later = synced.copy(rating = -1)
        assertEquals(later, writer.current("t", later))
    }

    @Test
    fun `a change from elsewhere that sync brings first wins over the remembered write`() = runTest {
        val writer = TitlePreferenceWriter { _, preference -> preference }
        writer.update("t", synced = { stale }) { it.copy(watchlisted = true) }
        // Sync never shows this write as such: another device rated the title meanwhile.
        val elsewhere = TitlePreference(watchlisted = true, watched = false, rating = -1)
        writer.reconcile(mapOf("t" to elsewhere))
        assertEquals(elsewhere, writer.current("t", elsewhere))
    }

    @Test
    fun `sync showing an earlier write of this device keeps the later one`() = runTest {
        val writer = TitlePreferenceWriter { _, preference -> preference }
        writer.update("t", synced = { stale }) { it.copy(watchlisted = true) }
        writer.update("t", synced = { stale }) { it.copy(watched = true) }
        // Sync has only reached the first write so far.
        val first = stale.copy(watchlisted = true)
        writer.reconcile(mapOf("t" to first))
        assertEquals(stale.copy(watchlisted = true, watched = true), writer.current("t", first))
    }

    @Test
    fun `a row removed elsewhere after this device's first write hands the title back to sync`() = runTest {
        var row: TitlePreference? = null
        val writer = TitlePreferenceWriter { _, preference -> preference }
        writer.update("t", synced = { row }) { it.copy(watchlisted = true) }
        // Sync reaches the first write before the second one starts, and is not reconciled in between.
        row = TitlePreference(watchlisted = true)
        writer.update("t", synced = { row }) { it.copy(watched = true) }
        // Another device then removes the row.
        writer.reconcile(emptyMap())
        assertEquals(null, writer.current("t", null))
    }

    @Test
    fun `a rejected write leaves the synced row in charge`() = runTest {
        val writer = TitlePreferenceWriter { _, _ -> null }
        writer.update("t", synced = { stale }) { it.copy(watchlisted = true) }
        assertEquals(stale, writer.current("t", stale))
    }
}
