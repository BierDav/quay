package quay.telemetry

import kotlin.test.Test
import kotlin.test.assertEquals

class RedactTest {
    @Test
    fun aStreamsTokenGoesAndTheRestStays() = assertEquals(
        "Connect timeout [url=https://quay.example/stream/[redacted]/video_0.m4s, timeout=10 s]",
        redacted("Connect timeout [url=https://quay.example/stream/eyJ.a-b_c/video_0.m4s, timeout=10 s]"),
    )

    @Test
    fun signInCodesGo() = assertEquals(
        "https://quay.example/?code=[redacted]&next=home and quay://auth?state=[redacted]",
        redacted("https://quay.example/?code=abc123&next=home and quay://auth?state=xyz"),
    )

    @Test
    fun ordinaryTextStays() = "Playback stopped at 12:30, code=5".let { assertEquals(it, redacted(it)) }
}
