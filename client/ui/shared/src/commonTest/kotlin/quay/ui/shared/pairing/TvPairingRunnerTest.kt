package quay.ui.shared.pairing

import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import quay.api.generated.models.PairingDTO
import quay.api.generated.models.PairingPollDTO
import quay.api.generated.models.ProfileDTO
import quay.api.generated.models.SessionDTO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Instant

private class ServerPairings(private val name: String) : TvPairingApi {
    var started = 0
    var approved = false

    override suspend fun start() = PairingDTO(
        code = "$name-${++started}",
        expiresAt = Instant.fromEpochSeconds(600),
        interval = 3,
        pollToken = "$name-token",
        verificationUrl = "https://$name/pair",
    )

    override suspend fun poll(pollToken: String) = if (approved) {
        PairingPollDTO(
            PairingPollDTO.Status.APPROVED,
            session = SessionDTO(profile = ProfileDTO(id = "p", username = "viewer"), token = "$name-session"),
        )
    } else {
        PairingPollDTO(PairingPollDTO.Status.PENDING)
    }
}

class TvPairingRunnerTest {
    @Test
    fun aScreenShownAgainKeepsTheRunningPairing() = runTest {
        val runner = TvPairingRunner(backgroundScope)
        val server = ServerPairings("a.example")
        val kept = mutableListOf<Pair<String, String>>()
        val finish: suspend (String, SessionDTO) -> Boolean = { origin, session ->
            kept += origin to session.token
            true
        }
        val first = runner.pair("https://a.example", { server }, finish)
        runCurrent()
        val again = runner.pair("https://a.example", { server }, finish)
        assertSame(first, again)
        assertEquals(1, server.started)

        server.approved = true
        advanceTimeBy(3_001)
        assertEquals(listOf("https://a.example" to "a.example-session"), kept)
    }

    @Test
    fun switchingServersStopsTheOldPairing() = runTest {
        val runner = TvPairingRunner(backgroundScope)
        val old = ServerPairings("old.example")
        val new = ServerPairings("new.example")
        val kept = mutableListOf<String>()
        val finish: suspend (String, SessionDTO) -> Boolean = { origin, _ ->
            kept += origin
            true
        }
        runner.pair("https://old.example", { old }, finish)
        runCurrent()
        runner.pair("https://new.example", { new }, finish)
        old.approved = true
        advanceTimeBy(10_000)
        assertEquals(emptyList(), kept, "an approval on the old server is never kept")

        new.approved = true
        advanceTimeBy(3_001)
        assertEquals(listOf("https://new.example"), kept)
    }

    @Test
    fun aSessionThatFailsToOpenBringsANewCode() = runTest {
        val runner = TvPairingRunner(backgroundScope)
        val server = ServerPairings("a.example").apply { approved = true }
        var attempts = 0
        val pairing = runner.pair("https://a.example", { server }) { _, _ -> ++attempts >= 2 }
        advanceTimeBy(6_001)
        assertEquals(2, attempts)
        assertEquals(2, server.started)
        assertEquals("a.example-2", pairing.state.value.code)
    }
}
