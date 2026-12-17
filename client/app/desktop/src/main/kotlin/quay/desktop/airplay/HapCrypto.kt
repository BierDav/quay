package quay.desktop.airplay

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.NamedParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The HomeKit (HAP) primitives AirPlay pairing uses, all from the JDK. */
internal object HapCrypto {
    private const val KEY_SIZE = 32
    private const val NONCE_SIZE = 12
    private val ED25519_PREFIX = hex("302a300506032b6570032100")
    private val X25519_PREFIX = hex("302a300506032b656e032100")

    /** HKDF-SHA512 (RFC 5869) of [secret] with these salt and info strings, 32 bytes long. */
    fun hkdf(salt: String, info: String, secret: ByteArray): ByteArray {
        val extract = Mac.getInstance("HmacSHA512")
        extract.init(SecretKeySpec(salt.toByteArray(), "HmacSHA512"))
        val prk = extract.doFinal(secret)
        val expand = Mac.getInstance("HmacSHA512")
        expand.init(SecretKeySpec(prk, "HmacSHA512"))
        expand.update(info.toByteArray())
        expand.update(1)
        return expand.doFinal().copyOf(KEY_SIZE)
    }

    /** ChaCha20-Poly1305 with a nonce shorter than 12 bytes padded with leading zeros, as HAP does. */
    fun seal(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray? = null): ByteArray =
        chacha(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plain)

    /** Opens what [seal] sealed; throws [AEADBadTagException] when it was tampered with or the key is wrong. */
    fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray? = null): ByteArray =
        chacha(Cipher.DECRYPT_MODE, key, nonce, aad).doFinal(sealed)

    /** The 12-byte nonce for message counter [counter]: four zero bytes, then the counter little-endian. */
    fun counterNonce(counter: Long): ByteArray = ByteArray(NONCE_SIZE) { i ->
        if (i < 4) 0 else (counter shr (8 * (i - 4))).toByte()
    }

    private fun chacha(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray?): Cipher {
        require(nonce.size <= NONCE_SIZE) { "Nonce too long" }
        val padded = ByteArray(NONCE_SIZE - nonce.size) + nonce
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(mode, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(padded))
        if (aad != null) cipher.updateAAD(aad)
        return cipher
    }

    /** A fresh Ed25519 key: its 32-byte seed and 32-byte public key. */
    fun newEd25519(): Pair<ByteArray, ByteArray> {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val seed = (pair.private as java.security.interfaces.EdECPrivateKey).bytes.orElseThrow()
        return seed to raw(pair.public)
    }

    /** Signs [message] with the Ed25519 key whose seed is [seed]. */
    fun sign(seed: ByteArray, message: ByteArray): ByteArray {
        val spec = EdECPrivateKeySpec(NamedParameterSpec.ED25519, seed)
        val key = KeyFactory.getInstance("Ed25519").generatePrivate(spec)
        return Signature.getInstance("Ed25519").run {
            initSign(key)
            update(message)
            sign()
        }
    }

    /** Whether [signature] is [publicKey]'s Ed25519 signature of [message]. */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = runCatching {
        val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(ED25519_PREFIX + publicKey))
        Signature.getInstance("Ed25519").run {
            initVerify(key)
            update(message)
            verify(signature)
        }
    }.getOrDefault(false)

    /** A fresh X25519 key pair; [raw] gives its public key's 32 bytes. */
    fun newX25519(): java.security.KeyPair = KeyPairGenerator.getInstance("X25519").generateKeyPair()

    /** The X25519 shared secret of [private] and the peer's 32-byte [peerPublic]. */
    fun x25519(private: PrivateKey, peerPublic: ByteArray): ByteArray {
        val peer = KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(X25519_PREFIX + peerPublic))
        return KeyAgreement.getInstance("X25519").run {
            init(private)
            doPhase(peer, true)
            generateSecret()
        }
    }

    /** The raw 32 bytes of an Ed25519 or X25519 public key (the end of its X.509 form). */
    fun raw(key: PublicKey): ByteArray = key.encoded.let { it.copyOfRange(it.size - KEY_SIZE, it.size) }

    /** The bytes a hexadecimal string spells. */
    fun hex(value: String): ByteArray = ByteArray(value.length / 2) {
        value.substring(2 * it, 2 * it + 2).toInt(16).toByte()
    }

    /** Lower-case hexadecimal. */
    fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}

/**
 * The encrypted framing HAP puts on a connection once paired: each frame is a 2-byte little-endian length (at most
 * 1024), that many bytes sealed with ChaCha20-Poly1305 (the length as additional data, a per-direction counter as
 * nonce), and the 16-byte tag.
 */
internal class HapFrameCipher(private val writeKey: ByteArray, private val readKey: ByteArray) {
    private var writeCounter = 0L
    private var readCounter = 0L

    /** Seals [plain] into as many frames as it needs. */
    @Synchronized
    fun encrypt(plain: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(plain.size + (plain.size / FRAME + 1) * (TAG + 2))
        var offset = 0
        do {
            val size = minOf(FRAME, plain.size - offset)
            val length = byteArrayOf(size.toByte(), (size shr 8).toByte())
            out.write(length)
            out.write(
                HapCrypto.seal(
                    writeKey,
                    HapCrypto.counterNonce(writeCounter++),
                    plain.copyOfRange(offset, offset + size),
                    length,
                ),
            )
            offset += size
        } while (offset < plain.size)
        return out.toByteArray()
    }

    /** Reads and opens one frame from [input]; throws [IOException] when it does not authenticate. */
    fun readFrame(input: InputStream): ByteArray {
        val length = readFully(input, 2)
        val size = (length[0].toInt() and 0xFF) or ((length[1].toInt() and 0xFF) shl 8)
        val sealed = readFully(input, size + TAG)
        return try {
            HapCrypto.open(readKey, HapCrypto.counterNonce(readCounter++), sealed, length)
        } catch (e: AEADBadTagException) {
            throw IOException("Encrypted frame did not authenticate", e)
        }
    }

    private fun readFully(input: InputStream, size: Int): ByteArray {
        val bytes = input.readNBytes(size)
        if (bytes.size < size) throw EOFException("Connection closed")
        return bytes
    }

    private companion object {
        const val FRAME = 1024
        const val TAG = 16
    }
}

/** Plain text read from a [HapFrameCipher]-framed stream, one frame at a time. */
internal class DecryptingInputStream(private val source: InputStream, private val cipher: HapFrameCipher) :
    InputStream() {
    private var buffer = ByteArray(0)
    private var position = 0

    override fun read(): Int {
        if (!fill()) return -1
        return buffer[position++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val count = minOf(len, buffer.size - position)
        System.arraycopy(buffer, position, b, off, count)
        position += count
        return count
    }

    private fun fill(): Boolean {
        while (position >= buffer.size) {
            buffer = try {
                cipher.readFrame(source)
            } catch (_: EOFException) {
                return false
            }
            position = 0
        }
        return true
    }
}
