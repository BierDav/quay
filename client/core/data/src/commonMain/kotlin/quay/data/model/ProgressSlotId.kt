package quay.data.model

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Fixed RFC 4122 namespace UUID shared with the Go server (`model.ProgressSlotNamespace`)
 * for deriving deterministic UUIDv5 row IDs for `(profile, title, episode)` watch-progress slots.
 */
private val PROGRESS_SLOT_NAMESPACE_BYTES: ByteArray = byteArrayOf(
    0x8b.toByte(),
    0x9a.toByte(),
    0x5c.toByte(),
    0x7e.toByte(),
    0x2e.toByte(),
    0x31.toByte(),
    0x4f.toByte(),
    0x4c.toByte(),
    0x9f.toByte(),
    0x2a.toByte(),
    0x1d.toByte(),
    0x7a.toByte(),
    0x6c.toByte(),
    0x4e.toByte(),
    0x00.toByte(),
    0x01.toByte(),
)

/**
 * Fixed RFC 4122 namespace UUID for deriving deterministic UUIDv5 operation IDs
 * (`SyncOperationDTO.opId`) from queued PowerSync `ps_crud` entries so network retries
 * and app restarts send the exact same idempotency key.
 */
private val SYNC_OP_NAMESPACE_BYTES: ByteArray = byteArrayOf(
    0x8b.toByte(),
    0x9a.toByte(),
    0x5c.toByte(),
    0x7e.toByte(),
    0x2e.toByte(),
    0x31.toByte(),
    0x4f.toByte(),
    0x4c.toByte(),
    0x9f.toByte(),
    0x2a.toByte(),
    0x1d.toByte(),
    0x7a.toByte(),
    0x6c.toByte(),
    0x4e.toByte(),
    0x00.toByte(),
    0x02.toByte(),
)

/**
 * Returns the canonical deterministic RFC 4122 UUIDv5 primary key for a watch-progress slot.
 *
 * Every Quay client and `PUT /v1/progress` on the server derive the exact same row ID for
 * `(profileId, titleId, episodeId)`, so two offline devices creating and editing progress
 * for the same slot never diverge onto conflicting row IDs.
 */
fun progressSlotId(profileId: ProfileId, titleId: TitleId, episodeId: EpisodeId?): String {
    val profileNorm = profileId.value.trim().lowercase()
    val titleNorm = titleId.value.trim().lowercase()
    val episodeNorm = episodeId?.value?.trim()?.lowercase().orEmpty()
    return uuidV5(PROGRESS_SLOT_NAMESPACE_BYTES, "$profileNorm:$titleNorm:$episodeNorm")
}

/**
 * Returns a deterministic RFC 4122 UUIDv5 idempotency key for a queued PowerSync CRUD operation.
 *
 * Derived from the local queue's durable unique [queueId] and the persisted `ps_crud` entry
 * fields, so retrying the same queued transaction after a dropped response or full app restart
 * always submits the identical `opId`, while independent devices/installations never collide.
 */
fun syncOperationId(
    queueId: String,
    transactionId: Int?,
    clientId: Int,
    op: String,
    table: String,
    rowId: String,
    data: Map<String, JsonElement>?,
): String {
    val normalizedQueue = queueId.trim()
    require(normalizedQueue.isNotEmpty()) { "queueId must be non-blank" }
    val canonicalData = data.orEmpty()
        .entries
        .sortedBy { it.key }
        .joinToString(separator = ",") { (k, v) -> "${JsonPrimitive(k)}:$v" }
    val txPart = transactionId ?: -1
    val rowPart = rowId.trim().lowercase()
    val name = "$normalizedQueue:$txPart:$clientId:$op:$table:$rowPart:{$canonicalData}"
    return uuidV5(SYNC_OP_NAMESPACE_BYTES, name)
}

@OptIn(ExperimentalUuidApi::class)
private fun uuidV5(namespaceBytes: ByteArray, name: String): String {
    val nameBytes = name.encodeToByteArray()
    val input = ByteArray(namespaceBytes.size + nameBytes.size)
    namespaceBytes.copyInto(input, destinationOffset = 0)
    nameBytes.copyInto(input, destinationOffset = namespaceBytes.size)

    val uuidBytes = sha1First16Bytes(input)
    uuidBytes[6] = ((uuidBytes[6].toInt() and 0x0F) or 0x50).toByte()
    uuidBytes[8] = ((uuidBytes[8].toInt() and 0x3F) or 0x80).toByte()
    return Uuid.fromByteArray(uuidBytes).toString()
}

private fun sha1First16Bytes(message: ByteArray): ByteArray {
    val bitLen = message.size.toLong() * 8L
    val paddedLen = ((message.size + 9 + 63) / 64) * 64
    val padded = ByteArray(paddedLen)
    message.copyInto(padded)
    padded[message.size] = 0x80.toByte()
    for (i in 0 until 8) {
        padded[paddedLen - 8 + i] = ((bitLen ushr (56 - i * 8)) and 0xFFL).toByte()
    }

    var h0 = 0x67452301
    var h1 = 0xEFCDAB89.toInt()
    var h2 = 0x98BADCFE.toInt()
    var h3 = 0x10325476
    var h4 = 0xC3D2E1F0.toInt()
    val w = IntArray(80)

    var offset = 0
    while (offset < paddedLen) {
        for (i in 0 until 16) {
            val base = offset + i * 4
            w[i] = ((padded[base].toInt() and 0xFF) shl 24) or
                ((padded[base + 1].toInt() and 0xFF) shl 16) or
                ((padded[base + 2].toInt() and 0xFF) shl 8) or
                (padded[base + 3].toInt() and 0xFF)
        }
        for (i in 16 until 80) {
            w[i] = (w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]).rotateLeft(1)
        }

        var a = h0
        var b = h1
        var c = h2
        var d = h3
        var e = h4
        for (i in 0 until 80) {
            val f: Int
            val k: Int
            when {
                i < 20 -> {
                    f = (b and c) or (b.inv() and d)
                    k = 0x5A827999
                }

                i < 40 -> {
                    f = b xor c xor d
                    k = 0x6ED9EBA1
                }

                i < 60 -> {
                    f = (b and c) or (b and d) or (c and d)
                    k = 0x8F1BBCDC.toInt()
                }

                else -> {
                    f = b xor c xor d
                    k = 0xCA62C1D6.toInt()
                }
            }
            val temp = a.rotateLeft(5) + f + e + k + w[i]
            e = d
            d = c
            c = b.rotateLeft(30)
            b = a
            a = temp
        }

        h0 += a
        h1 += b
        h2 += c
        h3 += d
        h4 += e
        offset += 64
    }

    val words = intArrayOf(h0, h1, h2, h3)
    val out = ByteArray(16)
    for (i in words.indices) {
        val word = words[i]
        out[i * 4] = ((word ushr 24) and 0xFF).toByte()
        out[i * 4 + 1] = ((word ushr 16) and 0xFF).toByte()
        out[i * 4 + 2] = ((word ushr 8) and 0xFF).toByte()
        out[i * 4 + 3] = (word and 0xFF).toByte()
    }
    return out
}
