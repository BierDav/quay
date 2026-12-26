package quay.ui.shared.screens

import androidx.compose.runtime.mutableStateOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TitlePreferenceStateTest {
    private val saved = mutableListOf<TitlePreference>()

    private fun state(synced: TitlePreference = TitlePreference()) = TitlePreferenceState(
        mutableStateOf(synced.watchlisted),
        mutableStateOf(synced.watched),
        mutableStateOf(synced.rating),
        saved::add,
    )

    @Test
    fun `each change is saved together with what was set before`() {
        val state = state(TitlePreference(rating = 1))

        state.toggleWatchlisted()
        state.toggleWatched()

        assertTrue(state.watchlisted)
        assertTrue(state.watched)
        assertEquals(TitlePreference(watchlisted = true, rating = 1), saved.first())
        assertEquals(TitlePreference(watchlisted = true, watched = true, rating = 1), saved.last())
    }

    @Test
    fun `a dislike takes the place of a like, and a second press takes it back`() {
        val state = state(TitlePreference(rating = 1))
        assertTrue(state.liked)

        state.toggleDisliked()
        assertFalse(state.liked)
        assertTrue(state.disliked)

        state.toggleDisliked()
        assertFalse(state.disliked)
        assertEquals(listOf(-1, null), saved.map { it.rating })
    }
}
