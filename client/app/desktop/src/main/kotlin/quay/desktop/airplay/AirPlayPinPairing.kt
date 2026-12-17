package quay.desktop.airplay

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable

/**
 * First-time pairing with the code a receiver shows: [start] makes it show the code, [finish] proves it and saves the
 * pairing in [store] under the receiver's id, so that [AirPlaySession.open] can use it from then on.
 */
class AirPlayPinPairing(private val receiver: AirPlayReceiver, private val store: AirPlayCredentialStore) : Closeable {
    private val lock = Mutex()
    private var connection: AirPlayConnection? = null
    private var setup: HapPairing.PinSetup? = null

    @Volatile
    private var closed = false

    /** POST /pair-pin-start: the receiver shows its 4-digit code. Starting again shows a new code. */
    suspend fun start() {
        lock.withLock {
            withContext(Dispatchers.IO) {
                check(!closed) { "Pairing is closed" }
                drop()
                val fresh = AirPlayConnection.connect(receiver.host, receiver.port)
                connection = fresh
                try {
                    HapPairing.pinStart(fresh)
                    setup = HapPairing.pinSetup(fresh)
                } catch (e: java.io.IOException) {
                    drop()
                    throw e
                }
            }
        }
    }

    /**
     * Pairs with [pin], the code the receiver shows, and saves the pairing. Throws [AirPlayWrongPin] when it is not the
     * receiver's code; [start] again (for a new code) before trying another.
     */
    suspend fun finish(pin: String) {
        lock.withLock {
            withContext(Dispatchers.IO) {
                val pending = checkNotNull(setup) { "Call start() first" }
                try {
                    val credentials = pending.finish(pin.trim())
                    store.save(receiver.id, credentials.encode())
                } finally {
                    drop()
                }
            }
        }
    }

    private fun drop() {
        setup = null
        connection?.close()
        connection = null
    }

    /** Drops the connection; safe to call more than once. */
    override fun close() {
        closed = true
        setup = null
        connection?.close()
        connection = null
    }
}
