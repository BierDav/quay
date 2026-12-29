package quay.ui.shared.pairing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.jetbrains.compose.resources.StringResource
import quay.api.QuayApiClient
import quay.api.generated.models.PairingCodeInputBody
import quay.telemetry.Usage
import quay.ui.resources.Res
import quay.ui.resources.pair_failed
import quay.ui.resources.pair_limited
import quay.ui.resources.pair_not_found
import quay.ui.shared.QuayPlatformBridge

/** A TV waiting for its code to be approved. */
data class PairingRequest(val code: String, val deviceName: String)

/** How the server answered a pairing call made with a session. */
sealed interface PairingAnswer<out T> {
    data class Ok<T>(val value: T) : PairingAnswer<T>

    /** No TV is waiting for this code: mistyped, expired or already answered. */
    data object NotFound : PairingAnswer<Nothing>

    /** Too many unknown codes in a short time. */
    data object Limited : PairingAnswer<Nothing>

    data object Failed : PairingAnswer<Nothing>
}

/** The pairing calls a signed-in device makes to approve or deny a TV. */
interface PairingApprovalApi {
    suspend fun lookup(code: String): PairingAnswer<PairingRequest>

    suspend fun approve(code: String): PairingAnswer<Unit>

    suspend fun deny(code: String): PairingAnswer<Unit>
}

/** [PairingApprovalApi] with the signed-in session of [platform]. */
class QuayPairingApprovalApi(private val platform: QuayPlatformBridge) : PairingApprovalApi {
    override suspend fun lookup(code: String): PairingAnswer<PairingRequest> = call { client ->
        val response = client.auth.lookupPairing(PairingCodeInputBody(code = code))
        answer(response.status) { response.body().let { PairingRequest(it.code, it.deviceName) } }
    }

    override suspend fun approve(code: String): PairingAnswer<Unit> = call { client ->
        answer(client.auth.approvePairing(PairingCodeInputBody(code = code)).status) { Usage.feature("sign_in_tv") }
    }

    override suspend fun deny(code: String): PairingAnswer<Unit> = call { client ->
        answer(client.auth.denyPairing(PairingCodeInputBody(code = code)).status) {}
    }

    private suspend fun <T> call(block: suspend (QuayApiClient) -> PairingAnswer<T>): PairingAnswer<T> = try {
        platform.withApi(block)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") _: Exception,
    ) {
        PairingAnswer.Failed
    }

    private suspend fun <T> answer(status: Int, body: suspend () -> T): PairingAnswer<T> = when (status) {
        in HTTP_OK..HTTP_LAST_OK -> PairingAnswer.Ok(body())
        HTTP_NOT_FOUND -> PairingAnswer.NotFound
        HTTP_TOO_MANY -> PairingAnswer.Limited
        else -> PairingAnswer.Failed
    }

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_LAST_OK = 299
        const val HTTP_NOT_FOUND = 404
        const val HTTP_TOO_MANY = 429
    }
}

/** Where approving a TV is: typing its code, asked to confirm it, or finished. */
sealed interface PairingApprovalState {
    val busy: Boolean
    val error: StringResource?

    data class Entering(
        val code: String = "",
        override val busy: Boolean = false,
        override val error: StringResource? = null,
    ) : PairingApprovalState

    data class Confirming(
        val request: PairingRequest,
        override val busy: Boolean = false,
        override val error: StringResource? = null,
    ) : PairingApprovalState

    /** [approved] true: the TV is signing in; false: it was turned away. */
    data class Done(val request: PairingRequest, val approved: Boolean) : PairingApprovalState {
        override val busy get() = false
        override val error: StringResource? get() = null
    }
}

/**
 * Approving a TV's sign-in on a signed-in device: type (or open a link with) the code, check which TV it is, then
 * approve or decline it. Declining tells the TV, which shows a new code.
 */
class PairingApproval(private val api: PairingApprovalApi, code: String = "") {
    private val mutableState =
        MutableStateFlow<PairingApprovalState>(PairingApprovalState.Entering(typedPairingCode(code)))
    val state: StateFlow<PairingApprovalState> = mutableState.asStateFlow()

    fun type(input: String) {
        mutableState.update { current ->
            if (current is PairingApprovalState.Entering && !current.busy) {
                PairingApprovalState.Entering(typedPairingCode(input))
            } else {
                current
            }
        }
    }

    /** Looks up the typed code. */
    suspend fun lookUp() {
        val entering = mutableState.value as? PairingApprovalState.Entering ?: return
        if (entering.busy || !isCompletePairingCode(entering.code)) return
        mutableState.value = entering.copy(busy = true, error = null)
        mutableState.value = when (val answer = api.lookup(entering.code)) {
            is PairingAnswer.Ok -> PairingApprovalState.Confirming(answer.value)
            else -> entering.copy(busy = false, error = answer.message())
        }
    }

    suspend fun approve() = answer(approved = true)

    suspend fun decline() = answer(approved = false)

    /** Back to an empty code, to sign in another TV. */
    fun reset() {
        mutableState.value = PairingApprovalState.Entering()
    }

    private suspend fun answer(approved: Boolean) {
        val confirming = mutableState.value as? PairingApprovalState.Confirming ?: return
        if (confirming.busy) return
        mutableState.value = confirming.copy(busy = true, error = null)
        val code = confirming.request.code
        val answer = if (approved) api.approve(code) else api.deny(code)
        mutableState.value = when (answer) {
            is PairingAnswer.Ok -> PairingApprovalState.Done(confirming.request, approved)

            // The code ran out or was answered elsewhere meanwhile: start over with it, so the error shows there.
            PairingAnswer.NotFound -> PairingApprovalState.Entering(confirming.request.code, error = answer.message())

            else -> confirming.copy(busy = false, error = answer.message())
        }
    }
}

private fun PairingAnswer<*>.message(): StringResource = when (this) {
    PairingAnswer.NotFound -> Res.string.pair_not_found
    PairingAnswer.Limited -> Res.string.pair_limited
    else -> Res.string.pair_failed
}
