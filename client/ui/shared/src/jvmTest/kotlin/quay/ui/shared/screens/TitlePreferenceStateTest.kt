package quay.ui.shared.screens

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TitlePreferenceStateTest {
    private val saved = mutableListOf<TitlePreference>()

    private fun CoroutineScope.state(
        synced: TitlePreference?,
        first: CompletableDeferred<Unit>? = null,
    ): TitlePreferenceState {
        val writer = TitlePreferenceWriter { _, preference ->
            saved += preference
            if (saved.size == 1) first?.await()
            preference
        }
        return TitlePreferenceState("film", synced, this, writer)
    }

    @Test
    fun `each change is saved together with what was set before`() = runTest {
        val state = state(TitlePreference(rating = 1))

        state.toggleWatchlisted()
        state.toggleWatched()
        runCurrent()

        assertTrue(state.watchlisted)
        assertTrue(state.watched)
        assertEquals(TitlePreference(watchlisted = true, rating = 1), saved.first())
        assertEquals(TitlePreference(watchlisted = true, watched = true, rating = 1), saved.last())
    }

    @Test
    fun `a dislike takes the place of a like, and a second press takes it back`() = runTest {
        val state = state(TitlePreference(rating = 1))
        assertTrue(state.liked)

        state.toggleDisliked()
        assertFalse(state.liked)
        assertTrue(state.disliked)

        state.toggleDisliked()
        assertFalse(state.disliked)
        runCurrent()
        assertEquals(listOf(-1, null), saved.map { it.rating })
    }

    @Test
    fun `a quick dislike waits for the like and survives its delayed sync`() = runTest {
        val first = CompletableDeferred<Unit>()
        val state = state(TitlePreference(), first)
        state.toggleLiked()
        state.toggleDisliked()
        runCurrent()
        assertTrue(state.disliked)
        assertEquals(listOf(1), saved.map { it.rating })

        first.complete(Unit)
        runCurrent()
        assertEquals(listOf(1, -1), saved.map { it.rating })
        state.reconcile(saved.first())
        assertTrue(state.disliked)
        state.reconcile(saved.last())
        state.reconcile(TitlePreference())
        assertFalse(state.disliked)
    }

    @Test
    fun `a rejected dislike restores the accepted like before the next change`() = runTest {
        val writer = TitlePreferenceWriter { _, preference ->
            saved += preference
            preference.takeUnless { it.rating == -1 }
        }
        val state = TitlePreferenceState("film", TitlePreference(), this, writer)
        state.toggleLiked()
        state.toggleDisliked()
        runCurrent()
        assertTrue(state.liked)
        state.toggleWatched()
        runCurrent()
        assertEquals(TitlePreference(watched = true, rating = 1), saved.last())
    }

    @Test
    fun `a click before the first read cannot replace an existing rating with defaults`() = runTest {
        val state = state(null)
        state.toggleWatched()
        runCurrent()
        assertTrue(saved.isEmpty())
        state.reconcile(TitlePreference(rating = 1))
        state.toggleWatched()
        runCurrent()
        assertEquals(TitlePreference(watched = true, rating = 1), saved.single())
    }
}
