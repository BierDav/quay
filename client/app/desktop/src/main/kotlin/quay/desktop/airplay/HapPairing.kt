package quay.desktop.airplay

import quay.desktop.airplay.HapCrypto.toHex
import java.io.IOException
import java.util.UUID

/**
 * A long-term pairing with one receiver, in pyatv's text form ("ltpk:ltsk:atv_id:client_id", each hex): the
 * receiver's Ed25519 public key, this client's Ed25519 seed, the receiver's pairing id, and this client's.
 */
internal class HapCredentials(
    val receiverPublicKey: ByteArray,
    val clientSeed: ByteArray,
    val receiverPairingId: ByteArray,
    val clientPairingId: ByteArray,
) {
    /** The text form [parse] reads. */
    fun encode(): String = listOf(receiverPublicKey, clientSeed, receiverPairingId, clientPairingId)
        .joinToString(":") { it.toHex() }

    companion object {
        /** Reads [encode]'s form; null when [text] is not one. */
        fun parse(text: String?): HapCredentials? {
            val bytes = text?.trim()?.split(':')
                ?.takeIf { parts -> parts.size == 4 && parts.all { it.isNotEmpty() && it.length % 2 == 0 } }
                ?.let { parts -> runCatching { parts.map(HapCrypto::hex) }.getOrNull() }
                ?.takeIf { it[0].size == 32 && it[1].size == 32 }
                ?: return null
            return HapCredentials(bytes[0], bytes[1], bytes[2], bytes[3])
        }
    }
}

/** A pairing step the receiver turned down (an Error item, or an HTTP error status). */
internal class HapPairingRefused(message: String, val error: Int? = null) : IOException(message)

/**
 * The HomeKit pairing AirPlay receivers speak over HTTP on their control connection: pair-setup with the code on
 * screen (X-Apple-HKP 3), transient pair-setup with the fixed code 3939 (X-Apple-HKP 4), and pair-verify of a stored
 * pairing. Each returns the secret the control channel's keys come from; [encryptControl] switches the connection to
 * those keys.
 */
internal object HapPairing {
    private const val TRANSIENT_PIN = "3939"
    private const val HKP_PIN = 3
    private const val HKP_TRANSIENT = 4

    private fun headers(hkp: Int) = listOf(
        "User-Agent" to "AirPlay/320.20",
        "Connection" to "keep-alive",
        "X-Apple-HKP" to hkp.toString(),
        "Content-Type" to "application/octet-stream",
    )

    /** POST /pair-pin-start: the receiver shows its code. */
    fun pinStart(connection: AirPlayConnection) {
        val response = connection.http("POST", "/pair-pin-start", headers = headers(HKP_PIN))
        if (response.status !in 200..299) throw IOException("Receiver refused /pair-pin-start (${response.status})")
    }

    /** Pair-setup M1 and M2 with the code on screen; [PinSetup.finish] does the rest. */
    fun pinSetup(connection: AirPlayConnection): PinSetup {
        val m2 = post(
            connection,
            "/pair-setup",
            HKP_PIN,
            Tlv8.encode(Tlv8.METHOD to byteArrayOf(0), Tlv8.STATE to byteArrayOf(1)),
        )
        return PinSetup(connection, m2.required(Tlv8.SALT), m2.required(Tlv8.PUBLIC_KEY))
    }

    /** Pair-setup after M2: M3 to M6 with the code the user typed. */
    class PinSetup internal constructor(
        private val connection: AirPlayConnection,
        private val salt: ByteArray,
        private val serverPublic: ByteArray,
    ) {
        /** Sends the proof of [pin]; throws [AirPlayWrongPin] when it is not the receiver's code. */
        fun finish(pin: String): HapCredentials = exchangeKeys(prove(pin))

        /** M3 and M4: proves [pin] and checks the receiver's proof; returns the SRP session key. */
        private fun prove(pin: String): ByteArray {
            val srp = SrpClient("Pair-Setup", pin)
            val proof = srp.process(salt, serverPublic)
            val m4 = try {
                post(
                    connection,
                    "/pair-setup",
                    HKP_PIN,
                    Tlv8.encode(
                        Tlv8.STATE to byteArrayOf(3),
                        Tlv8.PUBLIC_KEY to srp.publicKey,
                        Tlv8.PROOF to proof,
                    ),
                )
            } catch (e: HapPairingRefused) {
                val wrongCode = e.error == Tlv8.ERROR_AUTHENTICATION
                throw if (wrongCode) AirPlayWrongPin("The receiver did not take that code") else e
            }
            if (!srp.verifyServerProof(m4.required(Tlv8.PROOF))) {
                throw AirPlayWrongPin("The receiver's proof does not match that code")
            }
            return srp.sessionKey
        }

        /** M5 and M6: swaps long-term Ed25519 keys, sealed with the session [key]. */
        private fun exchangeKeys(key: ByteArray): HapCredentials {
            val setupKey = HapCrypto.hkdf("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", key)
            val (seed, publicKey) = HapCrypto.newEd25519()
            val pairingId = UUID.randomUUID().toString().uppercase().toByteArray()
            val controllerX = HapCrypto.hkdf("Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", key)
            val signature = HapCrypto.sign(seed, controllerX + pairingId + publicKey)
            val m5 = Tlv8.encode(
                Tlv8.IDENTIFIER to pairingId,
                Tlv8.PUBLIC_KEY to publicKey,
                Tlv8.SIGNATURE to signature,
            )
            val m6 = post(
                connection,
                "/pair-setup",
                HKP_PIN,
                Tlv8.encode(
                    Tlv8.STATE to byteArrayOf(5),
                    Tlv8.ENCRYPTED_DATA to HapCrypto.seal(setupKey, "PS-Msg05".toByteArray(), m5),
                ),
            )
            val inner = Tlv8.decode(
                openOrThrow(setupKey, "PS-Msg06", m6.required(Tlv8.ENCRYPTED_DATA)),
            )
            val receiverId = inner.required(Tlv8.IDENTIFIER)
            val receiverKey = inner.required(Tlv8.PUBLIC_KEY)
            val accessoryX =
                HapCrypto.hkdf("Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info", key)
            if (!HapCrypto.verify(receiverKey, accessoryX + receiverId + receiverKey, inner.required(Tlv8.SIGNATURE))) {
                throw IOException("The receiver's pairing signature does not verify")
            }
            return HapCredentials(receiverKey, seed, receiverId, pairingId)
        }
    }

    /**
     * Pair-verify with [credentials]: an X25519 exchange both sides sign with their long-term keys. Returns the shared
     * secret; throws [IOException] when the receiver no longer knows the pairing or is not the one paired with.
     */
    fun verify(connection: AirPlayConnection, credentials: HapCredentials): ByteArray {
        val ephemeral = HapCrypto.newX25519()
        val ownPublic = HapCrypto.raw(ephemeral.public)
        val m2 = post(
            connection,
            "/pair-verify",
            HKP_PIN,
            Tlv8.encode(Tlv8.STATE to byteArrayOf(1), Tlv8.PUBLIC_KEY to ownPublic),
        )
        val serverPublic = m2.required(Tlv8.PUBLIC_KEY)
        val shared = HapCrypto.x25519(ephemeral.private, serverPublic)
        val verifyKey = HapCrypto.hkdf("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", shared)
        val inner = Tlv8.decode(openOrThrow(verifyKey, "PV-Msg02", m2.required(Tlv8.ENCRYPTED_DATA)))
        val identifier = inner.required(Tlv8.IDENTIFIER)
        if (!identifier.contentEquals(credentials.receiverPairingId)) {
            throw IOException("A different receiver answered pair-verify")
        }
        val signed = serverPublic + identifier + ownPublic
        if (!HapCrypto.verify(credentials.receiverPublicKey, signed, inner.required(Tlv8.SIGNATURE))) {
            throw IOException("The receiver's pair-verify signature does not verify")
        }
        val signature = HapCrypto.sign(credentials.clientSeed, ownPublic + credentials.clientPairingId + serverPublic)
        val m3 = Tlv8.encode(Tlv8.IDENTIFIER to credentials.clientPairingId, Tlv8.SIGNATURE to signature)
        post(
            connection,
            "/pair-verify",
            HKP_PIN,
            Tlv8.encode(
                Tlv8.STATE to byteArrayOf(3),
                Tlv8.ENCRYPTED_DATA to HapCrypto.seal(verifyKey, "PV-Msg03".toByteArray(), m3),
            ),
        )
        return shared
    }

    /**
     * Transient pair-setup (M1 to M4 with the fixed code 3939), which receivers that allow it accept without a code on
     * screen; never calls /pair-pin-start. Returns the SRP session key.
     */
    fun transient(connection: AirPlayConnection): ByteArray {
        val m2 = post(
            connection,
            "/pair-setup",
            HKP_TRANSIENT,
            Tlv8.encode(
                Tlv8.METHOD to byteArrayOf(0),
                Tlv8.STATE to byteArrayOf(1),
                Tlv8.FLAGS to byteArrayOf(Tlv8.FLAG_TRANSIENT.toByte()),
            ),
        )
        val srp = SrpClient("Pair-Setup", TRANSIENT_PIN)
        val proof = srp.process(m2.required(Tlv8.SALT), m2.required(Tlv8.PUBLIC_KEY))
        val m4 = post(
            connection,
            "/pair-setup",
            HKP_TRANSIENT,
            Tlv8.encode(Tlv8.STATE to byteArrayOf(3), Tlv8.PUBLIC_KEY to srp.publicKey, Tlv8.PROOF to proof),
        )
        if (!srp.verifyServerProof(m4.required(Tlv8.PROOF))) throw HapPairingRefused("Transient proof mismatch")
        return srp.sessionKey
    }

    /** Switches [connection] to the control channel's keys, derived from [secret]. */
    fun encryptControl(connection: AirPlayConnection, secret: ByteArray) {
        connection.enableEncryption(
            writeKey = HapCrypto.hkdf("Control-Salt", "Control-Write-Encryption-Key", secret),
            readKey = HapCrypto.hkdf("Control-Salt", "Control-Read-Encryption-Key", secret),
        )
    }

    private fun post(connection: AirPlayConnection, path: String, hkp: Int, body: ByteArray): Map<Int, ByteArray> {
        val response = connection.http("POST", path, body, headers(hkp))
        val tlv = runCatching { Tlv8.decode(response.body) }.getOrDefault(emptyMap())
        val error = tlv[Tlv8.ERROR]?.firstOrNull()?.toInt()?.and(0xFF)
        if (error != null) {
            val backOff = tlv[Tlv8.BACK_OFF]?.let { " (try again in ${littleEndian(it)} s)" }.orEmpty()
            throw HapPairingRefused("Receiver answered $path with error $error$backOff", error)
        }
        if (response.status !in 200..299) {
            throw HapPairingRefused("Receiver answered $path with ${response.start.substringAfter(' ')}")
        }
        return tlv
    }

    private fun littleEndian(bytes: ByteArray): Long =
        bytes.foldIndexed(0L) { i, acc, b -> acc or ((b.toLong() and 0xFF) shl (8 * i)) }

    private fun openOrThrow(key: ByteArray, nonce: String, sealed: ByteArray): ByteArray = try {
        HapCrypto.open(key, nonce.toByteArray(), sealed)
    } catch (e: javax.crypto.AEADBadTagException) {
        throw IOException("The receiver's $nonce did not decrypt", e)
    }

    private fun Map<Int, ByteArray>.required(type: Int): ByteArray =
        this[type] ?: throw IOException("Pairing answer lacks TLV item $type")
}
