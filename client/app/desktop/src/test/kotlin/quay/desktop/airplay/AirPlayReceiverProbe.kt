package quay.desktop.airplay

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Harmless checks against a real receiver on the network, skipped unless `QUAY_AIRPLAY_PROBE` names one:
 *
 *     QUAY_AIRPLAY_PROBE=bedroom-tv ./gradlew :app:desktop:test --tests '*AirPlayReceiverProbe' --rerun
 *
 * It browses, opens a session with an empty credential store (so transient pairing, never /pair-pin-start), and reads
 * /playback-info and /info over the encrypted connection. Nothing it sends changes what the receiver shows.
 */
class AirPlayReceiverProbe {
    @Test
    fun `browse and open a transient session to a real receiver`() = runBlocking {
        val name = System.getenv("QUAY_AIRPLAY_PROBE")
        assumeTrue("QUAY_AIRPLAY_PROBE is not set", !name.isNullOrBlank())

        val receivers = AirPlayDiscovery.browse()
        receivers.forEach { println("found $it playsVideo=${it.playsVideo}") }
        val receiver = assertNotNull(receivers.firstOrNull { it.name == name }, "$name did not answer")
        if (name == "bedroom-tv") {
            assertEquals(
                AirPlayReceiver(
                    "02:00:00:10:86:56",
                    "bedroom-tv",
                    "192.168.6.236",
                    7000,
                    0x038BCF46_007F8AD0L,
                    0x244,
                    "Q60DD",
                ),
                receiver,
            )
        }
        assertTrue(receiver.playsVideo)

        val store = object : AirPlayCredentialStore {
            override fun load(receiverId: String): String? = null

            override fun save(receiverId: String, credentials: String) = error("Probe must not pair")

            override fun forget(receiverId: String) = Unit
        }
        AirPlaySession.open(receiver, store).use { session ->
            val playback = session.request { it.http("GET", "/playback-info") }
            println("encrypted GET /playback-info: ${playback.start}, ${playback.plist() ?: playback.body.size}")
            println("status(): ${session.status()}")
            val info = session.request { it.http("GET", "/info") }
            println("encrypted GET /info: ${info.start}, name=${info.plist()?.get("name")}")
            assertEquals(200, info.status)
            assertEquals(receiver.name, info.plist()?.get("name"))
        }
    }
}
