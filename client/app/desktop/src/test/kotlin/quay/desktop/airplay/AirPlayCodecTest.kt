package quay.desktop.airplay

import quay.desktop.airplay.HapCrypto.toHex
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The encodings and parsing underneath the AirPlay sender, against fixed and captured data. */
class AirPlayCodecTest {
    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/airplay/$name")) { "missing test resource $name" }.readBytes()

    @Test
    fun `tlv8 round trips and splits values longer than 255 bytes`() {
        val long = ByteArray(700) { it.toByte() }
        val encoded = Tlv8.encode(
            Tlv8.STATE to byteArrayOf(3),
            Tlv8.PUBLIC_KEY to long,
            Tlv8.PROOF to ByteArray(0),
        )
        // 3 bytes for the state, 700 bytes in items of 255 + 255 + 190 (2 header bytes each), 2 for the empty proof.
        assertEquals(3 + 700 + 3 * 2 + 2, encoded.size)
        assertEquals(Tlv8.PUBLIC_KEY, encoded[3].toInt())
        assertEquals(255, encoded[4].toInt() and 0xFF)
        val decoded = Tlv8.decode(encoded)
        assertContentEquals(byteArrayOf(3), decoded[Tlv8.STATE])
        assertContentEquals(long, decoded[Tlv8.PUBLIC_KEY])
        assertContentEquals(ByteArray(0), decoded[Tlv8.PROOF])
        assertFailsWith<IllegalArgumentException> { Tlv8.decode(byteArrayOf(1, 5, 0)) }
    }

    @Test
    fun `binary plist round trips every type`() {
        val value = linkedMapOf(
            "string" to "bedroom-tv",
            "unicode" to "Wohnzimmer – Küche",
            "small" to 7L,
            "medium" to 70_000L,
            "large" to 0x038BCF46_007F8AD0L,
            "negative" to -5L,
            "real" to 1.5,
            "yes" to true,
            "no" to false,
            "data" to byteArrayOf(1, 2, 3),
            "date" to Instant.parse("2026-12-17T10:00:00Z"),
            "list" to listOf(1L, "two", listOf(3.0)),
            "nested" to mapOf("value" to mapOf("flags" to 0L)),
            "long string" to "x".repeat(40),
            "empty" to emptyMap<String, Any?>(),
        )
        val decoded = BinaryPlist.decode(BinaryPlist.encode(value)) as Map<*, *>
        assertEquals(value.keys.toList(), decoded.keys.toList())
        for ((key, expected) in value) {
            if (expected is ByteArray) {
                assertContentEquals(expected, decoded[key] as ByteArray, key)
            } else {
                assertEquals(expected, decoded[key], key)
            }
        }
        // Int encodes like Long; a big dictionary needs two-byte references.
        val big = (0 until 300).associate { "k$it" to it }
        assertEquals(big.mapValues { it.value.toLong() }, BinaryPlist.decode(BinaryPlist.encode(big)))
    }

    @Test
    fun `binary plist decodes bedroom-tv's real info answer`() {
        // GET http://192.168.6.236:7000/info, its serial number blanked out with X's of the same length.
        val info = BinaryPlist.decode(resource("bedroom-tv-info.bplist")) as Map<*, *>
        assertEquals("bedroom-tv", info["name"])
        assertEquals("Q60DD", info["model"])
        assertEquals("02:00:00:10:86:56", info["deviceID"])
        assertEquals(580L, info["statusFlags"])
        assertEquals(AirPlayReceiver.parseFeatures("0x7F8AD0,0x38BCF46"), info["features"])
        val displays = info["displays"] as List<*>
        assertEquals(1920L, (displays.single() as Map<*, *>)["widthPixels"])
        val capabilities = info["playbackCapabilities"] as Map<*, *>
        assertEquals(true, capabilities["supportsInterstitials"])
    }

    @Test
    fun `features read both halves and pad the low one`() {
        assertEquals(0x038BCF46_007F8AD0L, AirPlayReceiver.parseFeatures("0x7F8AD0,0x38BCF46"))
        assertEquals(0x0001C340_445D0A00L, AirPlayReceiver.parseFeatures("0x445D0A00,0x1C340"))
        assertEquals(0x5A7FFFF7L, AirPlayReceiver.parseFeatures("0x5A7FFFF7"))
        assertEquals(0L, AirPlayReceiver.parseFeatures("nonsense"))
        assertEquals(0L, AirPlayReceiver.parseFeatures(null))

        val tv = receiver(AirPlayReceiver.parseFeatures("0x7F8AD0,0x38BCF46"))
        val airportExpress = receiver(AirPlayReceiver.parseFeatures("0x445D0A00,0x1C340"))
        assertTrue(tv.playsVideo)
        assertFalse(airportExpress.playsVideo)
        assertTrue(receiver(1L).playsVideo)
        // bedroom-tv plays video only through AirPlay video v2's play queue.
        assertTrue(tv.queuesVideo)
        assertFalse(receiver(1L).queuesVideo)
        assertFalse(receiver(1L or (1L shl 49)).queuesVideo)
    }

    @Test
    fun `discovery reads bedroom-tv's real mdns answer`() {
        val records = AirPlayDiscovery.DnsRecords()
        records.add(resource("bedroom-tv-mdns.bin"), InetAddress.getByName("192.168.6.236"))
        val tv = records.receivers().single()
        assertEquals(
            AirPlayReceiver(
                id = "02:00:00:10:86:56",
                name = "bedroom-tv",
                host = "192.168.6.236",
                port = 7000,
                features = 0x038BCF46_007F8AD0L,
                flags = 0x244,
                model = "Q60DD",
            ),
            tv,
        )
        assertTrue(tv.playsVideo)
        assertEquals(37, AirPlayDiscovery.query().size)
    }

    @Test
    fun `srp client matches srptools for fixed values`() {
        // From srptools (pyatv's SRP) with a = a1 x 32, b = 5c x 32, salt below, password 1234, SHA-512, 3072 bits.
        val srp = SrpClient("Pair-Setup", "1234", HapCrypto.hex("a1".repeat(32)))
        assertEquals(SRP_A, srp.publicKey.toHex())
        val proof = srp.process(HapCrypto.hex("7d2f0a9c4b6e1f3a8c5d2e7b9f4a1c6e"), HapCrypto.hex(SRP_B))
        assertEquals(SRP_K, srp.sessionKey.toHex())
        assertEquals(SRP_M1, proof.toHex())
        assertTrue(srp.verifyServerProof(HapCrypto.hex(SRP_M2)))
        assertFalse(srp.verifyServerProof(ByteArray(64)))

        val wrong = SrpClient("Pair-Setup", "4321", HapCrypto.hex("a1".repeat(32)))
        val wrongProof = wrong.process(HapCrypto.hex("7d2f0a9c4b6e1f3a8c5d2e7b9f4a1c6e"), HapCrypto.hex(SRP_B))
        assertFalse(wrongProof.contentEquals(proof))
        assertFalse(wrong.verifyServerProof(HapCrypto.hex(SRP_M2)))
    }

    @Test
    fun `hkdf and frame encryption match pyatv`() {
        assertEquals(
            "75351b5006483ed7627b0eb7b7b9544acb26083b995453239e08991d166012fd",
            HapCrypto.hkdf("Control-Salt", "Control-Write-Encryption-Key", ByteArray(32) { 3 }).toHex(),
        )
        // pyatv's HAPSession(output 01 x 32, input 02 x 32).encrypt(bytes(range(256)) * 6).
        val plain = ByteArray(1536) { it.toByte() }
        val sealed = HapFrameCipher(ByteArray(32) { 1 }, ByteArray(32) { 2 }).encrypt(plain)
        assertEquals(1572, sealed.size)
        assertEquals(
            "020f57ebc03e4146fd833413d06b91fd68741a26b2a8d7774ef468086880c637",
            MessageDigest.getInstance("SHA-256").digest(sealed).toHex(),
        )
    }

    @Test
    fun `frames round trip between the two ends`() {
        val a = ByteArray(32) { 7 }
        val b = ByteArray(32) { 9 }
        val sender = HapFrameCipher(writeKey = a, readKey = b)
        val receiver = HapFrameCipher(writeKey = b, readKey = a)
        val first = ByteArray(3000) { (it * 31).toByte() }
        val second = "GET /playback-info HTTP/1.1\r\n\r\n".toByteArray()
        val stream =
            DecryptingInputStream(ByteArrayInputStream(sender.encrypt(first) + sender.encrypt(second)), receiver)
        assertContentEquals(first + second, stream.readAllBytes())

        // A flipped bit fails authentication rather than giving garbage.
        val tampered = HapFrameCipher(a, b).encrypt(second).also { it[5] = (it[5].toInt() xor 1).toByte() }
        assertFailsWith<java.io.IOException> {
            DecryptingInputStream(ByteArrayInputStream(tampered), HapFrameCipher(b, a)).readAllBytes()
        }
    }

    @Test
    fun `credentials keep pyatv's text form`() {
        val credentials =
            HapCredentials(ByteArray(32) { 1 }, ByteArray(32) { 2 }, "tv".toByteArray(), "me".toByteArray())
        val text = credentials.encode()
        assertEquals("01".repeat(32) + ":" + "02".repeat(32) + ":7476:6d65", text)
        val parsed = checkNotNull(HapCredentials.parse(text))
        assertContentEquals(credentials.clientSeed, parsed.clientSeed)
        assertContentEquals(credentials.receiverPairingId, parsed.receiverPairingId)
        assertNull(HapCredentials.parse("nonsense"))
        assertNull(HapCredentials.parse(null))
    }

    @Test
    fun `playback info maps to a status`() {
        assertEquals(
            AirPlayStatus(positionSeconds = 3.5, durationSeconds = 120.0, playing = true),
            AirPlaySession.parseStatus(mapOf("duration" to 120.0, "position" to 3.5, "rate" to 1.0)),
        )
        assertEquals(false, AirPlaySession.parseStatus(mapOf("duration" to 60L, "rate" to 0.0))?.playing)
        assertNull(AirPlaySession.parseStatus(mapOf("readyToPlay" to false)))
        assertNull(AirPlaySession.parseStatus(null))
        assertFailsWith<AirPlayPlaybackError> {
            AirPlaySession.parseStatus(mapOf("error" to mapOf("code" to -12938L, "domain" to "CoreMediaErrorDomain")))
        }
    }

    @Test
    fun `a queue item starts where it is asked to, in nanoseconds`() {
        val item = AirPlaySession.queueItem("https://tv.example/master.m3u8", 30.5)
        assertEquals("https://tv.example/master.m3u8", item["Content-Location"])
        assertEquals("streaming", item["mediaType"])
        assertEquals<Map<*, Long>>(
            mapOf("flags" to 1L, "value" to 30_500_000_000L, "epoch" to 0L, "timescale" to 1_000_000_000L),
            (item["Start-Position"] as Map<*, *>).mapValues { (it.value as Number).toLong() },
        )
        assertTrue(item.getValue("uuid") != AirPlaySession.queueItem("https://tv.example/master.m3u8", 0.0)["uuid"])
        assertFalse("Start-Position" in AirPlaySession.queueItem("https://tv.example/master.m3u8", 0.0))
    }

    @Test
    fun `queued playback info maps to a status`() {
        fun time(value: Long, flags: Int = 1) = mapOf("value" to value, "timescale" to 1000L, "flags" to flags)
        assertEquals(
            AirPlayStatus(positionSeconds = 31.527, durationSeconds = 600.0, playing = true),
            AirPlaySession.parseQueuedStatus(
                mapOf(
                    "rate" to 1L,
                    "position" to time(31_527),
                    "duration" to time(600_000),
                    "playbackState" to "playing",
                ),
            ),
        )
        assertEquals(
            false,
            AirPlaySession.parseQueuedStatus(mapOf("rate" to 0L, "duration" to time(600_000)))?.playing,
        )
        // Nothing loaded yet: its duration is not valid.
        assertNull(AirPlaySession.parseQueuedStatus(mapOf("rate" to 0L, "duration" to time(0, flags = 0))))
        assertNull(
            AirPlaySession.parseQueuedStatus(mapOf("duration" to time(600_000), "playbackState" to "stopped")),
        )
        assertNull(AirPlaySession.parseQueuedStatus(null))
    }

    @Test
    fun `a receiver's command on the event channel is read from its nested plist`() {
        val command = mapOf("type" to "playbackState", "name" to "paused")
        val body = BinaryPlist.encode(mapOf("params" to mapOf("data" to BinaryPlist.encode(command))))
        assertEquals(command, EventChannel.decodeCommand(body))
        assertNull(EventChannel.decodeCommand(BinaryPlist.encode(mapOf("params" to mapOf<String, Any?>()))))
        assertNull(EventChannel.decodeCommand("not a plist".toByteArray()))
    }

    @Test
    fun `timing answers echo the request's send time`() {
        val request = ByteArray(32).also {
            it[0] = 0x80.toByte()
            for (i in 24 until 32) it[i] = i.toByte()
        }
        val answer = TimingResponder.answer(request, nowMillis = 1_000_500)
        assertEquals(32, answer.size)
        assertEquals(0x80.toByte(), answer[0])
        assertEquals(0xD3.toByte(), answer[1])
        assertContentEquals(request.copyOfRange(24, 32), answer.copyOfRange(8, 16))
        // 1000 s after 1970 is 2208989800 s after 1900; .5 s is 0x80000000.
        assertEquals("83aa8268" + "80000000", answer.copyOfRange(16, 24).toHex())
        assertContentEquals(answer.copyOfRange(16, 24), answer.copyOfRange(24, 32))
    }

    private fun receiver(features: Long) =
        AirPlayReceiver("id", "name", "127.0.0.1", 7000, features, flags = 0, model = null)

    private companion object {
        const val SRP_A =
            "6a469542332f25309f2f010eb487e24b38b3ffee516ae3eca5875cf172679a031153a5ea9708cb38976975c5bf1e755c" +
                "2520420456eb18cdf230359505fe98df4c80a0630f305d91b94e817662309bc06775583f5f3dca554982075a6f6f4d87" +
                "aaaec1e562b58e74c7e80ed13a0922f1a02b54f9c90bf6acf7e83504122f7327dcc9633acff4f50bbea563ff687cab70" +
                "fa211e873355fdc4b19614add2e18556a39542217d863e0b0e230bcfe72d4e91eb4fb1556371dda22a95a6ddc9e9ae8c" +
                "515956233fcd4d315e09b8040fb85c85bd97e75d5f4456af0242f5811b7c4ae695dbf5b5e0166fe51ba62eb037bda353" +
                "56bb7c8fa0f2a031390301f110ffc005ff319681b414c8b0c6e554dacf2142a230bf3726f3c070b97d3ba979726fc349" +
                "83f8e577487f4e1f22018c32e5e684de3ec0c178378166f9747f8a2e1bd0cb1de93932157883d2bb79b1f9a366e74bdd" +
                "819fbb5251b923b865e21f9b7048b04e6442c31805fd3a9d1041bd2afebb2dc12ddbc330e4f8f6b678ebe0ec54a9272f"
        const val SRP_B =
            "1ff8854ce6482ec8345fbf1fb5d93a4644c4f0d225b94dfb6e4ad406ba2d0493cc29846f53bc8129054f5864ad8ca476" +
                "b6a8423ee6401b4a3abc85bd3dfd5ee054ba49c5c1e1a5483b80e7c43af2a53c919340fbcbac6adf50ede9f821b89e4a" +
                "c817d24c60303970f7c89be8fc9bc7c1de0819d1eca118636bc6f1c4326ffcef9f2b9cb119f2b471721590f06d7a28ed" +
                "cc2b4282e61241767021c2744c7f525c81fa008f54c5df65b045fbc7e31a4ce3271e5a82610dde88e8fa677317a6b788" +
                "56ade4c79aeec4c2d6e997d6b9eb9fd00ba8d7419d5bc0b0e0c5441caa21358b60c6e6820179a763caf261d090a2ba3e" +
                "1dd0e52b7e0427524990519c4e6e9da89d47967cff23574f46677683a9b009a354dbad3cc79b6fa5d3d1bc46418d8f3c" +
                "eb38fd875939ee3d10992598fe83a6dc86b36daea4f6de0f999be112726552e8beea1204f8e9f1ec750c677f64f8fcf6" +
                "180c4e1d5aea9e3cb6b432ac92e6296c2b0d3cb42be0b172cd9986f9f8283e8606269b5107b02f04b3460b957586bb92"
        const val SRP_K =
            "b52b1b0d9408b36bf25ce5627267a93fcf0d0550c80cb4146fa9f3b528626ae0ce52dd5073567568e14ecd701d096246" +
                "e61c0cedc215ddd1912836b35c875a8e"
        const val SRP_M1 =
            "12f6047ffaceab9f234fc11837c08f211988211303a8d66585e72e6bdb9ce8caccedcce22fa90385261cd5526c7419d3" +
                "2413e5c94bdd7d036274691a03471bb0"
        const val SRP_M2 =
            "873222364645a605b8341b131491d95baaac59d59f99965fe42d23d5e22f1a445712dec2096d1fcaf42f6d8c3084683f" +
                "45aeedd1efbb106819e25f2e14cfa66d"
    }
}
