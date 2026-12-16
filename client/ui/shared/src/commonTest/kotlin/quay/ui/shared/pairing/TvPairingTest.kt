package quay.ui.shared.pairing

import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import quay.api.generated.models.PairingDTO
import quay.api.generated.models.PairingPollDTO
import quay.api.generated.models.ProfileDTO
import quay.api.generated.models.SessionDTO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private val session = SessionDTO(profile = ProfileDTO(id = "p1", username = "viewer"), token = "quay_session_x")

/** A server whose pairings answer the polls queued for them, in order; an empty queue keeps them pending. */
private class FakePairingApi : TvPairingApi {
    var started = 0
    val polled = mutableListOf<String>()
    val polls = ArrayDeque<() -> PairingPollDTO>()
    var startFails = 0

    override suspend fun start(): PairingDTO {
        if (startFails > 0) {
            startFails--
            error("offline")
        }
        started++
        return PairingDTO(
            code = "CODE-000$started",
            expiresAt = Instant.fromEpochSeconds(600),
            interval = 3,
            pollToken = "token-$started",
            verificationUrl = "https://quay.example/pair?code=CODE-000$started",
        )
    }

    override suspend fun poll(pollToken: String): PairingPollDTO {
        polled += pollToken
        return polls.removeFirstOrNull()?.invoke() ?: PairingPollDTO(PairingPollDTO.Status.PENDING)
    }
}

class TvPairingTest {
    @Test
    fun showsACodeAndReturnsTheApprovedSession() = runTest {
        val api = FakePairingApi()
        val pairing = TvPairing(api)
        val result = async { pairing.awaitSession() }
        runCurrent()
        assertEquals("CODE-0001", pairing.state.value.code)
        assertEquals("https://quay.example/pair?code=CODE-0001", pairing.state.value.verificationUrl)

        advanceTimeBy(3_001)
        assertEquals(listOf("token-1"), api.polled)
        assertFalse(result.isCompleted)

        api.polls += { PairingPollDTO(PairingPollDTO.Status.APPROVED, session = session) }
        advanceTimeBy(3_000)
        assertEquals(session, result.await())
        assertTrue(pairing.state.value.signingIn)
        assertEquals(1, api.started)
    }

    @Test
    fun expiredAndDeclinedCodesAreReplaced() = runTest {
        val api = FakePairingApi()
        val pairing = TvPairing(api)
        api.polls += { PairingPollDTO(PairingPollDTO.Status.EXPIRED) }
        api.polls += { PairingPollDTO(PairingPollDTO.Status.DENIED) }
        val result = async { pairing.awaitSession() }

        advanceTimeBy(3_001)
        assertEquals("CODE-0002", pairing.state.value.code)
        assertFalse(pairing.state.value.declined)

        advanceTimeBy(3_000)
        assertEquals("CODE-0003", pairing.state.value.code)
        assertTrue(pairing.state.value.declined, "the TV says why its code changed")
        assertEquals(listOf("token-1", "token-2"), api.polled)

        api.polls += { PairingPollDTO(PairingPollDTO.Status.PENDING) }
        advanceTimeBy(3_000)
        assertTrue(pairing.state.value.declined, "pending polls keep the note")
        result.cancel()
    }

    @Test
    fun anUnreachableServerIsTriedAgain() = runTest {
        val api = FakePairingApi().apply { startFails = 2 }
        val pairing = TvPairing(api)
        val result = async { pairing.awaitSession() }
        runCurrent()
        assertTrue(pairing.state.value.unreachable)
        assertNull(pairing.state.value.code)

        advanceTimeBy(10_001)
        assertEquals("CODE-0001", pairing.state.value.code)
        assertFalse(pairing.state.value.unreachable)

        api.polls += { error("offline") }
        advanceTimeBy(3_000)
        assertTrue(pairing.state.value.unreachable)
        assertEquals("CODE-0001", pairing.state.value.code, "a poll that fails keeps the code, which still works")

        api.polls += { PairingPollDTO(PairingPollDTO.Status.APPROVED, session = session) }
        advanceTimeBy(3_000)
        assertEquals(session, result.await())
    }
}
