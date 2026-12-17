package quay.desktop.airplay

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The client side of SRP-6a as HomeKit pair-setup uses it: the 3072-bit group of RFC 5054, generator 5, SHA-512, and
 * every number hashed at the group's full width (384 bytes), as Apple's HAP accessory code does.
 *
 * @param username always "Pair-Setup" for AirPlay.
 * @param password the code the receiver shows (or 3939 for transient pairing).
 * @param privateKey the secret exponent `a`; random unless a test fixes it.
 */
internal class SrpClient(
    private val username: String,
    private val password: String,
    privateKey: ByteArray = ByteArray(PRIVATE_SIZE).also { SecureRandom().nextBytes(it) },
) {
    private val a = BigInteger(1, privateKey)
    private val bigA = G.modPow(a, N)

    /** The public value `A`, padded to the group's width. */
    val publicKey: ByteArray = pad(bigA)

    /** The shared session key `K = H(S)`, set by [process]. */
    lateinit var sessionKey: ByteArray
        private set

    private lateinit var expectedServerProof: ByteArray

    /**
     * Takes the receiver's [salt] and public value [serverPublic] and returns the client's proof `M1`; afterwards
     * [sessionKey] is set and [verifyServerProof] can check the receiver's `M2`.
     */
    fun process(salt: ByteArray, serverPublic: ByteArray): ByteArray {
        val bigB = BigInteger(1, serverPublic)
        require(bigB.mod(N).signum() != 0) { "Receiver sent an invalid SRP public value" }
        val u = BigInteger(1, sha512(pad(bigA), pad(bigB)))
        require(u.signum() != 0) { "Receiver sent an invalid SRP public value" }
        val x = BigInteger(1, sha512(salt, sha512("$username:$password".toByteArray())))
        val k = BigInteger(1, sha512(pad(N), pad(G)))
        val base = bigB.subtract(k.multiply(G.modPow(x, N))).mod(N)
        val s = base.modPow(a.add(u.multiply(x)), N)
        sessionKey = sha512(pad(s))
        val hn = sha512(pad(N))
        val hg = sha512(byteArrayOf(G.toInt().toByte()))
        val xor = ByteArray(hn.size) { (hn[it].toInt() xor hg[it].toInt()).toByte() }
        val proof = sha512(xor, sha512(username.toByteArray()), salt, pad(bigA), pad(bigB), sessionKey)
        expectedServerProof = sha512(pad(bigA), proof, sessionKey)
        return proof
    }

    /** Whether [proof] is the receiver's `M2 = H(A | M1 | K)`, which only a receiver that knew the code can make. */
    fun verifyServerProof(proof: ByteArray): Boolean = MessageDigest.isEqual(proof, expectedServerProof)

    private companion object {
        const val PRIVATE_SIZE = 32
        val N = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
                "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
                "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
                "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
                "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
                "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
                "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
            16,
        )
        val G: BigInteger = BigInteger.valueOf(5)
        val WIDTH = (N.bitLength() + 7) / 8

        fun pad(value: BigInteger): ByteArray {
            // BigInteger adds a sign byte when the top bit is set; drop it, then pad to the width.
            val bytes = value.toByteArray().takeLast(WIDTH).toByteArray()
            return ByteArray(WIDTH - bytes.size) + bytes
        }

        fun sha512(vararg parts: ByteArray): ByteArray {
            val digest = MessageDigest.getInstance("SHA-512")
            for (part in parts) digest.update(part)
            return digest.digest()
        }
    }
}
