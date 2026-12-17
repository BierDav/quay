package quay.desktop.cast

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import quay.api.generated.models.ConnectPlayback
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.connect.CastOutcome
import quay.ui.shared.connect.ConnectReceiver
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The Mac's relay casting a public HLS sample to a real AirPlay TV, skipped unless `QUAY_AIRPLAY_PLAY` names one:
 *
 *     QUAY_AIRPLAY_PLAY=bedroom-tv ./gradlew :app:desktop:test --tests '*AirPlayRelayProbe' --rerun
 *
 * `QUAY_AIRPLAY_URL` plays another HLS stream instead, such as one Quay's server gave for a video.
 *
 * It plays on the TV for about half a minute: from 30 s in, then paused, moved to 120 s, resumed, moved to 300 s as it
 * plays and stopped, each as Connect's commands for the Mac would, checking what the relay reports to Connect after
 * each.
 */
class AirPlayRelayProbe {
    @Test
    fun `cast, pause, seek, resume and stop on a real TV`() = runBlocking {
        val name = System.getenv("QUAY_AIRPLAY_PLAY")
        assumeTrue("QUAY_AIRPLAY_PLAY is not set", !name.isNullOrBlank())
        val reports = Collections.synchronizedList(mutableListOf<ConnectPlayback?>())
        val relay = AirPlayRelay(
            selfId = "probe",
            link = MacAirPlayConnector,
            stream = { RelayStream(System.getenv("QUAY_AIRPLAY_URL") ?: SAMPLE, resumeSeconds = null) },
            report = { playback ->
                reports += playback
                println(
                    "report: ${playback?.let {
                        "${it.positionSeconds} / ${it.durationSeconds} paused=${it.paused}"
                    }}",
                )
            },
        )
        relay.refresh()
        val tv = relay.receivers.first { it.name == name }
        val mac = relay.receiver(NoPlayer)
        assertEquals(CastOutcome.Handled, relay.cast(tv.id, REQUEST.copy(startPositionSeconds = 30.0), from = "phone"))

        suspend fun awaitReport(what: String, check: (ConnectPlayback) -> Boolean) = withTimeout(20.seconds) {
            while (reports.lastOrNull()?.let(check) != true) delay(200)
            println("ok: $what -> ${reports.last()}")
        }
        awaitReport("plays from 30 s") { !it.paused && it.positionSeconds in 31.0..60.0 && it.durationSeconds > 0 }
        mac.pause()
        awaitReport("paused") { it.paused }
        mac.seek(120.0)
        awaitReport("moved to 120 s") { it.positionSeconds in 119.0..140.0 }
        mac.resume()
        awaitReport("plays on") { !it.paused && it.positionSeconds > 121.0 }
        mac.seek(300.0)
        awaitReport("plays on from 300 s") { !it.paused && it.positionSeconds in 301.0..330.0 }
        mac.stop()
        withTimeout(10.seconds) { while (relay.active || reports.lastOrNull() != null) delay(200) }
        assertTrue(!relay.active)
        println("ok: stopped")
    }

    private object NoPlayer : ConnectReceiver {
        override fun play(request: PlaybackRequest) = error("the Mac's player must stay shut")
        override fun pause() = error("the Mac's player must stay shut")
        override fun resume() = error("the Mac's player must stay shut")
        override fun seek(positionSeconds: Double) = error("the Mac's player must stay shut")
        override fun stop() = error("the Mac's player must stay shut")
    }

    private companion object {
        /** Apple's public fMP4 HLS sample, packaged as Quay packages its videos. */
        const val SAMPLE =
            "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8"
        val REQUEST = PlaybackRequest(
            titleId = "probe",
            episodeId = null,
            videoId = "probe",
            title = "AirPlay probe",
            subtitle = null,
        )
    }
}
