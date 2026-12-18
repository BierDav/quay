package quay.ui.shared.restore

import quay.ui.shared.navigation.QuayRoute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UiStateKeeperTest {
    private class FakeStorage(var text: String? = null, val failRead: Boolean = false) : UiStateStorage {
        var writes = 0

        override fun read(profileId: String): String? {
            if (failRead) error("disk on fire")
            return text
        }

        override fun write(profileId: String, value: String) {
            writes++
            text = value
        }
    }

    private class Clock(var nowMs: Long = 1_000_000L) {
        fun advance(ms: Long) {
            nowMs += ms
        }
    }

    private val show = QuayRoute.TitleDetail("show-1")
    private val episode = SavedPlayer(
        titleId = "show-1",
        episodeId = "episode-3",
        videoId = "video-3",
        title = "Show",
        subtitle = "S1 E3",
        positionMs = 754_000L,
        playing = true,
    )

    private fun keeper(storage: FakeStorage, clock: Clock = Clock()) = UiStateKeeper(storage, "profile", clock::nowMs)

    private fun saved(player: SavedPlayer?, savedAtMs: Long) =
        SavedUi(SAVED_UI_VERSION, savedAtMs, listOf(SavedPage(QuayRoute.Home)), player)

    @Test
    fun playsOnWithinAMinuteOfQuittingWhilePlaying() {
        val quit = 5_000_000L
        val ui = saved(episode, quit)
        assertTrue(ui.resumesPlaying(quit))
        assertTrue(ui.resumesPlaying(quit + 30_000L))
        assertTrue(ui.resumesPlaying(quit + AUTOPLAY_WINDOW_MS), "exactly a minute later still counts")
        assertFalse(ui.resumesPlaying(quit + AUTOPLAY_WINDOW_MS + 1), "past a minute it opens paused")
        assertFalse(ui.resumesPlaying(quit - 1), "a clock that went back counts as long ago")
    }

    @Test
    fun aPausedVideoNeverPlaysOnByItself() {
        val ui = saved(episode.copy(playing = false), 5_000_000L)
        assertFalse(ui.resumesPlaying(5_000_000L))
        assertFalse(saved(null, 5_000_000L).resumesPlaying(5_000_000L))
    }

    @Test
    fun comesBackWhereItWas() {
        val storage = FakeStorage()
        val clock = Clock()
        val before = keeper(storage, clock)
        before.setStack(listOf(QuayRoute.Home, QuayRoute.Search, show))
        before.page(QuayRoute.Home).apply {
            scrollIndex = 12
            scrollOffset = 40
        }
        before.page(QuayRoute.Search).query = "dune"
        before.page(show).season = 2L
        before.updatePlayer(episode)
        clock.advance(20_000L)
        before.saveAndFreeze()

        clock.advance(30_000L)
        val after = keeper(storage, clock)
        assertEquals(listOf(QuayRoute.Home, QuayRoute.Search, show), after.initialStack)
        assertEquals(12 to 40, after.page(QuayRoute.Home).pendingScroll)
        assertEquals("dune", after.page(QuayRoute.Search).query)
        assertEquals(2L, after.page(show).season)

        val restored = assertNotNull(after.takeRestoredPlayback())
        assertTrue(restored.autoplay, "quit while playing 30 s ago")
        assertEquals(754.0, restored.request.startPositionSeconds)
        assertEquals("episode-3", restored.request.episodeId)
        assertFalse(restored.request.startPaused)
        assertNull(after.takeRestoredPlayback(), "the player comes back once")
    }

    @Test
    fun reopensPausedAMinuteAfterQuitting() {
        val storage = FakeStorage()
        val clock = Clock()
        keeper(storage, clock).apply {
            updatePlayer(episode)
            saveAndFreeze()
        }
        clock.advance(AUTOPLAY_WINDOW_MS + 1)
        val restored = assertNotNull(keeper(storage, clock).takeRestoredPlayback())
        assertFalse(restored.autoplay)
        assertTrue(restored.request.startPaused)
        assertEquals(754.0, restored.request.startPositionSeconds)
    }

    @Test
    fun startsOnHomeWhenNothingWasSaved() {
        val keeper = keeper(FakeStorage())
        assertNull(keeper.restored)
        assertEquals(listOf<QuayRoute>(QuayRoute.Home), keeper.initialStack)
        assertNull(keeper.takeRestoredPlayback())
    }

    @Test
    fun startsOnHomeWhenWhatWasSavedCannotBeRead() {
        for (text in listOf("", "{", "not json", "[]", """{"version":1}""", "\u0000\u0001garbage")) {
            val keeper = keeper(FakeStorage(text))
            assertNull(keeper.restored, "read $text")
            assertEquals(listOf<QuayRoute>(QuayRoute.Home), keeper.initialStack)
        }
        val failing = keeper(FakeStorage(failRead = true))
        assertNull(failing.restored)
        assertEquals(listOf<QuayRoute>(QuayRoute.Home), failing.initialStack)
    }

    @Test
    fun ignoresWhatAnotherVersionSaved() {
        val other = SavedUiCodec.encode(saved(episode, 1L).copy(version = SAVED_UI_VERSION + 1))
        assertNull(SavedUiCodec.decode(other))
        val keeper = keeper(FakeStorage(other))
        assertNull(keeper.restored)
        assertNull(keeper.takeRestoredPlayback())
    }

    @Test
    fun ignoresPagesThisVersionDoesNotHave() {
        val text =
            """{"version":$SAVED_UI_VERSION,"savedAtMs":1,"pages":[{"route":{"type":"quay.ui.shared.navigation.""" +
                """QuayRoute.Gone"}}]}"""
        assertNull(keeper(FakeStorage(text)).restored)
    }

    @Test
    fun aPageThatLeftTheStackForgetsItsScroll() {
        val storage = FakeStorage()
        val keeper = keeper(storage)
        keeper.setStack(listOf(QuayRoute.Home, show))
        keeper.page(show).scrollIndex = 4
        keeper.setStack(listOf(QuayRoute.Home))
        keeper.setStack(listOf(QuayRoute.Home, show))
        assertEquals(0, keeper.page(show).scrollIndex)
        assertEquals(listOf(SavedPage(QuayRoute.Home), SavedPage(show)), SavedUiCodec.decode(storage.text)?.pages)
    }

    @Test
    fun savesAtOnceOnPlayAndPauseButOnlyEveryFewSecondsWhilePlaying() {
        val storage = FakeStorage()
        val clock = Clock()
        val keeper = keeper(storage, clock)
        keeper.updatePlayer(episode)
        assertEquals(1, storage.writes)
        clock.advance(1_000L)
        keeper.updatePlayer(episode.copy(positionMs = 755_000L))
        assertEquals(1, storage.writes, "a second later the position waits")
        clock.advance(UiStateKeeper.PLAYER_SAVE_INTERVAL_MS)
        keeper.updatePlayer(episode.copy(positionMs = 760_000L))
        assertEquals(2, storage.writes)
        keeper.updatePlayer(episode.copy(positionMs = 760_000L, playing = false))
        assertEquals(3, storage.writes, "a pause saves at once")
        assertEquals(false, SavedUiCodec.decode(storage.text)?.player?.playing)
    }

    @Test
    fun closingThePlayerForgetsIt() {
        val storage = FakeStorage()
        val keeper = keeper(storage)
        keeper.updatePlayer(episode)
        keeper.playerClosed("another-video")
        assertNotNull(SavedUiCodec.decode(storage.text)?.player, "another player closing leaves this one")
        keeper.playerClosed(episode.videoId)
        assertNull(SavedUiCodec.decode(storage.text)?.player)
    }

    @Test
    fun whatItSavedOnTheWayDownStandsUntilThawed() {
        val storage = FakeStorage()
        val keeper = keeper(storage)
        keeper.updatePlayer(episode)
        keeper.saveAndFreeze()
        // The app closes the player and the profile as it quits.
        keeper.playerClosed(episode.videoId)
        keeper.setStack(emptyList())
        assertEquals(episode, SavedUiCodec.decode(storage.text)?.player)

        keeper.thaw()
        keeper.save()
        assertNull(SavedUiCodec.decode(storage.text)?.player)
    }

    @Test
    fun keepsTheLastRunsPlayerNotPlayingUntilItOpens() {
        val storage = FakeStorage()
        val clock = Clock()
        keeper(storage, clock).apply {
            updatePlayer(episode)
            saveAndFreeze()
        }
        val next = keeper(storage, clock)
        // Saved before the player reopened, it keeps the video but doesn't stretch the minute to play on.
        next.setStack(listOf(QuayRoute.Home, show))
        val saved = assertNotNull(SavedUiCodec.decode(storage.text)?.player)
        assertEquals(episode.videoId, saved.videoId)
        assertFalse(saved.playing)
        // The keeper still restores the original, which was playing.
        assertTrue(assertNotNull(next.takeRestoredPlayback()).autoplay)
    }

    @Test
    fun aFailedWriteLosesOnlyThatWrite() {
        val storage = object : UiStateStorage {
            var fail = true
            var text: String? = null

            override fun read(profileId: String): String? = null

            override fun write(profileId: String, value: String) {
                if (fail) error("disk full")
                text = value
            }
        }
        val keeper = UiStateKeeper(storage, "profile")
        keeper.setStack(listOf(QuayRoute.Home, show))
        storage.fail = false
        keeper.save()
        assertEquals(listOf(QuayRoute.Home, show), SavedUiCodec.decode(storage.text)?.pages?.map { it.route })
    }
}
