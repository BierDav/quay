package quay.ui.shared.pairing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import quay.api.QuayApiClient
import quay.api.generated.models.PairingDTO
import quay.api.generated.models.PairingPollDTO
import quay.api.generated.models.PollPairingInputBody
import quay.api.generated.models.SessionDTO
import quay.api.generated.models.StartPairingInputBody
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The letters and digits a pairing code uses: no 0/O or 1/I to mix up. */
private const val PAIRING_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
private const val PAIRING_CODE_LENGTH = 8
private const val PAIRING_HALF = PAIRING_CODE_LENGTH / 2

/**
 * What someone typed as a pairing code, shown as the TV shows it: capitals, the characters a code can't hold left
 * out, at most eight, with the dash after four (`abcd e` becomes `ABCD-E`).
 */
fun typedPairingCode(input: String): String {
    val chars = input.uppercase().filter { it in PAIRING_ALPHABET }.take(PAIRING_CODE_LENGTH)
    return if (chars.length >
        PAIRING_HALF
    ) {
        chars.substring(0, PAIRING_HALF) + "-" + chars.substring(PAIRING_HALF)
    } else {
        chars
    }
}

/** Whether [code] (as [typedPairingCode] shows it) is a whole code. */
fun isCompletePairingCode(code: String): Boolean = code.count { it in PAIRING_ALPHABET } == PAIRING_CODE_LENGTH

/** The pairing calls a TV makes, without a session. */
interface TvPairingApi {
    suspend fun start(): PairingDTO

    suspend fun poll(pollToken: String): PairingPollDTO
}

/** [TvPairingApi] against the Quay server at [server]; [deviceName] is what the approving phone shows. */
class QuayTvPairingApi(private val server: String, private val deviceName: String) : TvPairingApi {
    override suspend fun start(): PairingDTO = call { client ->
        val response = client.auth.startPairing(StartPairingInputBody(deviceName = deviceName))
        check(response.success) { "Starting a pairing failed (${response.status})" }
        response.body()
    }

    override suspend fun poll(pollToken: String): PairingPollDTO = call { client ->
        val response = client.auth.pollPairing(PollPairingInputBody(pollToken = pollToken))
        check(response.success) { "Polling a pairing failed (${response.status})" }
        response.body()
    }

    private suspend fun <T> call(block: suspend (QuayApiClient) -> T): T {
        val client = QuayApiClient(server, { null })
        return try {
            block(client)
        } finally {
            client.close()
        }
    }
}

/**
 * What a TV signing in from another device shows: the code and the address to approve it at ([code] and
 * [verificationUrl] are null until the server gave one), whether the last code was declined, whether the server
 * can't be reached right now, and whether an approval came in and the TV is signing in.
 */
data class TvPairingState(
    val code: String? = null,
    val verificationUrl: String? = null,
    val declined: Boolean = false,
    val unreachable: Boolean = false,
    val signingIn: Boolean = false,
)

/**
 * Signs a TV in from another device: shows a code, polls until someone approves it and returns that session. An
 * expired or declined code is replaced by a new one, and a server that can't be reached is tried again, so the TV
 * always shows a code that works.
 */
class TvPairing(private val api: TvPairingApi, private val retryDelay: Duration = 5.seconds) {
    private val mutableState = MutableStateFlow(TvPairingState())
    val state: StateFlow<TvPairingState> = mutableState.asStateFlow()

    /** Shows codes until one is approved, and returns its session. Cancel it to stop. */
    suspend fun awaitSession(): SessionDTO {
        mutableState.value = TvPairingState()
        var declined = false
        while (true) {
            val pairing = attempt { api.start() }
            if (pairing == null) {
                // The last code is gone or about to be; don't show it while there is no new one.
                mutableState.value = TvPairingState(declined = declined, unreachable = true)
                delay(retryDelay)
            } else {
                mutableState.value = TvPairingState(
                    code = pairing.code,
                    verificationUrl = pairing.verificationUrl,
                    declined = declined,
                )
                val answer = awaitAnswer(pairing)
                answer.session?.let { session ->
                    mutableState.update { it.copy(signingIn = true) }
                    return session
                }
                declined = answer.status == PairingPollDTO.Status.DENIED
            }
        }
    }

    /** Polls [pairing] until it is no longer pending: approved (with its session), denied or expired. */
    private suspend fun awaitAnswer(pairing: PairingDTO): PairingPollDTO {
        val interval = pairing.interval.coerceIn(1, MAX_INTERVAL_SECONDS).seconds
        var answer: PairingPollDTO? = null
        while (answer == null || answer.status == PairingPollDTO.Status.PENDING) {
            delay(interval)
            answer = attempt { api.poll(pairing.pollToken) }
        }
        return answer
    }

    /** [block], noting in the state whether the server answered; null when it didn't. */
    private suspend fun <T : Any> attempt(block: suspend () -> T): T? = try {
        block().also { mutableState.update { it.copy(unreachable = false) } }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") _: Exception,
    ) {
        mutableState.update { it.copy(unreachable = true) }
        null
    }

    private companion object {
        const val MAX_INTERVAL_SECONDS = 30L
    }
}

/**
 * Keeps a TV's pairing running in [scope], which outlives the sign-in screen: from each poll to keeping the approved
 * session, nothing the screen does (going away as the TV signs in, being shown again) can cancel it halfway, and a
 * screen shown again picks up the same code. One server at a time: pairing with another origin stops the old
 * pairing. Call it from the main thread.
 */
class TvPairingRunner(private val scope: CoroutineScope) {
    private var origin: String? = null
    private var current: TvPairing? = null
    private var job: Job? = null

    /**
     * The pairing for [origin], started with [api] unless one is running for it. [finish] keeps an approved session
     * with the origin it was approved on and returns whether the TV is now signed in; until then, codes keep coming.
     */
    fun pair(
        origin: String,
        api: () -> TvPairingApi,
        finish: suspend (origin: String, session: SessionDTO) -> Boolean,
    ): TvPairing {
        val running = current
        if (origin == this.origin && running != null && job?.isActive == true) return running
        job?.cancel()
        val pairing = TvPairing(api())
        this.origin = origin
        current = pairing
        job = scope.launch {
            do {
                val signedIn = finish(origin, pairing.awaitSession())
            } while (!signedIn)
        }
        return pairing
    }
}
