package quay.data.db

import kotlinx.coroutines.flow.first
import org.koin.dsl.koinApplication
import quay.data.di.ProfileSession
import quay.data.di.quayDataModule
import quay.data.model.DataResult
import quay.data.model.EpisodeId
import quay.data.model.LocalizedText
import quay.data.model.MarkerKind
import quay.data.model.MarkerSource
import quay.data.model.ProfileId
import quay.data.model.QuayError
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.VideoState
import quay.data.model.progressSlotId
import quay.data.repository.ProgressRepository
import quay.data.withNewStore
import quay.data.withStore
import quay.data.withTempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.time.Instant

class ConvertersAndModelsTest {
    @Test
    fun `instants read the same from ISO-8601 and every PostgreSQL TIMESTAMPTZ format`() = withNewStore { store ->
        val sameInstant = listOf(
            "2026-12-13T04:00:00Z",
            "2026-12-13T04:00:00.000Z",
            "2026-12-13 04:00:00+00",
            "2026-12-12 23:00:00-05",
            "2026-12-13 09:30:00+0530",
            "2026-12-13 09:30:00+05:30",
        )
        val read = (sameInstant + "2026-12-13 04:00:00.123456+00").map { text ->
            store.powerSync.execute(
                "INSERT OR REPLACE INTO profiles (id, username, updated_at) VALUES (?, 'ada', ?)",
                listOf(store.profileId.value, text),
            )
            store.session.database.read { profiles().get(store.profileId) }?.updatedAt
        }
        // Room's tables keep milliseconds, enough to order by.
        val expected = Instant.parse("2026-12-13T04:00:00Z")
        assertEquals(sameInstant.map { expected } + Instant.parse("2026-12-13T04:00:00.123Z"), read)
    }

    @Test
    fun `wire values this version doesn't know read as UNKNOWN`() {
        assertEquals(TitleKind.MOVIE, Converters.titleKind("movie"))
        assertEquals(TitleKind.SHOW, Converters.titleKind("show"))
        assertEquals(TitleKind.UNKNOWN, Converters.titleKind("documentary_v2"))
        assertEquals(VideoState.UNKNOWN, Converters.videoState("archived"))
        assertEquals(MarkerKind.UNKNOWN, Converters.markerKind("sponsor"))
        assertEquals(MarkerSource.UNKNOWN, Converters.markerSource("elsewhere"))
    }

    @Test
    fun `a title synced without the texts a later server added still reads`() = withNewStore { store ->
        store.powerSync.execute("INSERT INTO titles (id, kind, original_title) VALUES ('t', 'movie', 'Bare')")
        val title = store.session.database.watch { titles().detail(TitleId("t")) }.first()
        assertEquals("Bare", title?.summary?.name?.resolve("de", "Bare"))
        assertEquals(emptyList(), title?.genres)
    }

    @Test
    fun `LocalizedText resolves preferred language then alternate then fallback`() {
        val bilingual = LocalizedText(de = "Zurück in die Zukunft", en = "Back to the Future")
        assertEquals("Zurück in die Zukunft", bilingual.resolve("de-AT", fallback = "Orig"))
        assertEquals("Back to the Future", bilingual.resolve("en-US", fallback = "Orig"))

        val enOnly = LocalizedText(de = "  ", en = "Arrival")
        assertEquals("Arrival", enOnly.resolve("de", fallback = "Orig"))

        val empty = LocalizedText()
        assertEquals("Original Title", empty.resolve("en", fallback = "Original Title"))
    }

    @Test
    fun `DataResult carries typed domain failures without raw exceptions`() {
        val failure: DataResult<String> = DataResult.Failure(QuayError.Offline)
        assertEquals(DataResult.Failure(QuayError.Offline), failure)
    }

    @Test
    fun `progressSlotId matches Go server RFC 4122 UUIDv5 golden vectors`() {
        val profile = ProfileId("01950000-0000-7000-8000-000000000002")
        val title = TitleId("01950000-0000-7000-8000-000000000001")
        val episode = EpisodeId("01950000-0000-7000-8000-000000000004")

        assertEquals(
            "1c09add6-dcf9-5a63-b3e6-8c0132d1c478",
            progressSlotId(profile, title, episodeId = null),
        )
        assertEquals(
            "3b9428af-cdac-5254-aac3-5ea6453c672c",
            progressSlotId(profile, title, episodeId = episode),
        )
        assertEquals(
            "3b9428af-cdac-5254-aac3-5ea6453c672c",
            progressSlotId(
                ProfileId("01950000-0000-7000-8000-000000000002".uppercase()),
                TitleId(" 01950000-0000-7000-8000-000000000001 "),
                EpisodeId("01950000-0000-7000-8000-000000000004".uppercase()),
            ),
        )
    }

    @Test
    fun `quayDataModule isolates repositories per ProfileSession scope`() {
        val profileA = ProfileId("01950000-0000-7000-8000-0000000000a1")
        val profileB = ProfileId("01950000-0000-7000-8000-0000000000b2")
        withNewStore(profileA) { storeA ->
            withTempDir { dirB ->
                withStore(dirB, profileB) { storeB ->
                    val koinApp = koinApplication { modules(quayDataModule()) }
                    val scopeA = koinApp.koin.createScope<ProfileSession>(profileA.value, storeA.session)
                    val scopeB = koinApp.koin.createScope<ProfileSession>(profileB.value, storeB.session)

                    val repoA = scopeA.get<ProgressRepository>()
                    val repoB = scopeB.get<ProgressRepository>()
                    assertNotSame(repoA, repoB)

                    repoA.saveProgress(
                        profileId = profileA,
                        titleId = TitleId("01950000-0000-7000-8000-000000000001"),
                        episodeId = null,
                        positionSeconds = 42.0,
                        durationSeconds = 120.0,
                        watched = false,
                        now = Instant.parse("2026-12-13T04:00:00Z"),
                    )

                    assertEquals(1, repoA.watchProfileProgress(profileA).first().size)
                    assertEquals(0, repoB.watchProfileProgress(profileB).first().size)

                    scopeA.close()
                    assertEquals(0, repoB.watchProfileProgress(profileB).first().size)

                    scopeB.close()
                    koinApp.close()
                }
            }
        }
    }
}
