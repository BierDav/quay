package quay.ui.shared.pairing

import kotlinx.coroutines.test.runTest
import quay.ui.resources.Res
import quay.ui.resources.pair_limited
import quay.ui.resources.pair_not_found
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeApprovalApi : PairingApprovalApi {
    val waiting = mutableMapOf("ABCD-EFGH" to "Living room TV")
    val calls = mutableListOf<String>()
    var limited = false

    override suspend fun lookup(code: String): PairingAnswer<PairingRequest> {
        calls += "lookup $code"
        if (limited) return PairingAnswer.Limited
        return waiting[code]?.let { PairingAnswer.Ok(PairingRequest(code, it)) } ?: PairingAnswer.NotFound
    }

    override suspend fun approve(code: String) = answer("approve", code)

    override suspend fun deny(code: String) = answer("deny", code)

    private fun answer(what: String, code: String): PairingAnswer<Unit> {
        calls += "$what $code"
        return if (waiting.remove(code) != null) PairingAnswer.Ok(Unit) else PairingAnswer.NotFound
    }
}

class PairingApprovalTest {
    @Test
    fun typedCodesLookLikeTheTvs() {
        assertEquals("ABCD-EFGH", typedPairingCode("abcd efgh"))
        assertEquals("ABCD-E", typedPairingCode("ab-cd-e"))
        assertEquals("ABC", typedPairingCode("a0b1co"), "0, 1, I and O are never in a code")
        assertEquals("ABCD-EFGH", typedPairingCode("ABCDEFGHJK"))
        assertTrue(isCompletePairingCode("ABCD-EFGH"))
        assertFalse(isCompletePairingCode("ABCD-EFG"))
    }

    @Test
    fun approvesTheTvItShows() = runTest {
        val api = FakeApprovalApi()
        val approval = PairingApproval(api)
        approval.type("abcd-efg")
        approval.lookUp()
        assertEquals(emptyList(), api.calls, "an incomplete code is not looked up")

        approval.type("abcdefgh")
        approval.lookUp()
        val confirming = approval.state.value as PairingApprovalState.Confirming
        assertEquals(PairingRequest("ABCD-EFGH", "Living room TV"), confirming.request)

        approval.approve()
        assertEquals(PairingApprovalState.Done(confirming.request, approved = true), approval.state.value)
        assertEquals(listOf("lookup ABCD-EFGH", "approve ABCD-EFGH"), api.calls)

        approval.reset()
        assertEquals(PairingApprovalState.Entering(), approval.state.value)
    }

    @Test
    fun declineTellsTheServer() = runTest {
        val api = FakeApprovalApi()
        val approval = PairingApproval(api, code = "abcdefgh")
        approval.lookUp()
        approval.decline()
        assertEquals(listOf("lookup ABCD-EFGH", "deny ABCD-EFGH"), api.calls)
        assertFalse((approval.state.value as PairingApprovalState.Done).approved)
    }

    @Test
    fun unknownCodesAndTooManyTriesSayWhy() = runTest {
        val api = FakeApprovalApi()
        val approval = PairingApproval(api, code = "ZZZZ-ZZZZ")
        approval.lookUp()
        assertEquals(
            PairingApprovalState.Entering("ZZZZ-ZZZZ", error = Res.string.pair_not_found),
            approval.state.value,
        )

        api.limited = true
        approval.type("ABCD-EFGH")
        approval.lookUp()
        assertEquals(Res.string.pair_limited, approval.state.value.error)
    }

    @Test
    fun aCodeAnsweredMeanwhileGoesBackToTheField() = runTest {
        val api = FakeApprovalApi()
        val approval = PairingApproval(api, code = "ABCD-EFGH")
        approval.lookUp()
        api.waiting.clear() // expired, or approved on another phone
        approval.approve()
        assertEquals(
            PairingApprovalState.Entering("ABCD-EFGH", error = Res.string.pair_not_found),
            approval.state.value,
        )
    }
}
