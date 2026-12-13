package quay.data.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.koin.dsl.koinApplication
import quay.data.di.ProfileSession
import quay.data.di.quayDataModule
import quay.data.model.DataResult
import quay.data.model.EpisodeId
import quay.data.model.LocalizedText
import quay.data.model.ProfileId
import quay.data.model.QuayError
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.progressSlotId
import quay.data.repository.ProgressRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.time.Instant

class AdaptersAndModelsTest {
    @Test
    fun `InstantAdapter decodes ISO-8601 and PostgreSQL pgoutput TIMESTAMPTZ formats`() {
        val expected = Instant.parse("2026-12-13T04:00:00Z")
        assertEquals(expected, InstantAdapter.decode("2026-12-13T04:00:00Z"))
        assertEquals(expected, InstantAdapter.decode("2026-12-13 04:00:00+00"))
        assertEquals(expected, InstantAdapter.decode("2026-12-12 23:00:00-05"))
        assertEquals(expected, InstantAdapter.decode("2026-12-13 09:30:00+0530"))
        assertEquals(
            Instant.parse("2026-12-13T04:00:00.123456Z"),
            InstantAdapter.decode("2026-12-13 04:00:00.123456+00"),
        )
    }

    @Test
    fun `wireEnumAdapter falls back to UNKNOWN for unrecognized wire values`() {
        val adapter = wireEnumAdapter(TitleKind::wireValue, TitleKind.UNKNOWN)
        assertEquals(TitleKind.MOVIE, adapter.decode("movie"))
        assertEquals(TitleKind.SHOW, adapter.decode("show"))
        assertEquals(TitleKind.UNKNOWN, adapter.decode("documentary_v2"))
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
    fun `quayDataModule isolates repositories per ProfileSession scope`() = runTest {
        val driverA = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val driverB = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        QuayDatabase.Schema.create(driverA).await()
        QuayDatabase.Schema.create(driverB).await()

        val koinApp = koinApplication {
            modules(quayDataModule())
        }
        val profileA = ProfileId("01950000-0000-7000-8000-0000000000a1")
        val profileB = ProfileId("01950000-0000-7000-8000-0000000000b2")
        val scopeA = koinApp.koin.createScope<ProfileSession>(
            scopeId = profileA.value,
            source = ProfileSession(profileA, createQuayDatabase(driverA)),
        )
        val scopeB = koinApp.koin.createScope<ProfileSession>(
            scopeId = profileB.value,
            source = ProfileSession(profileB, createQuayDatabase(driverB)),
        )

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
        driverA.close()
        driverB.close()
    }
}
