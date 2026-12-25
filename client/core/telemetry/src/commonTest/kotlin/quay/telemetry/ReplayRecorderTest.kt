package quay.telemetry

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ReplayRecorderTest {
    private val sent = mutableListOf<ReplaySegment>()
    private val recorder = ReplayRecorder(page = "quay://test") { sent += it }

    @Test
    fun recordsAPageWithOneImageThatChanges() {
        recorder.interaction(0)
        recorder.frame(frame(1), 0)
        recorder.frame(frame(2), 1_000)
        recorder.pointer(10f, 20f, pressed = true, 1_500)
        recorder.flush(2_000)

        val segment = sent.single()
        assertEquals(0, segment.index)
        assertEquals(listOf(4, 2, 3, 3), segment.events.map { it.number("type") })
        assertEquals(
            listOf(0L, 0L, 1_000L, 1_500L),
            segment.events.map {
                it.getValue("timestamp").jsonPrimitive.content.toLong()
            },
        )
        val change = segment.events[2].getValue("data").jsonObject.getValue("attributes").jsonArray.single().jsonObject
        assertEquals(
            "data:image/webp;base64,Ag==",
            change.getValue("attributes").jsonObject.getValue("src").jsonPrimitive.content,
        )
    }

    @Test
    fun sendsAndPausesOnceTheUserIsIdle() {
        recorder.interaction(0)
        recorder.frame(frame(1), 0)
        assertTrue(recorder.wantsFrame(4_999))
        assertFalse(recorder.wantsFrame(5_000))
        assertEquals(1, sent.size)
        assertFalse(recorder.wantsFrame(60_000))
        assertEquals(1, sent.size)

        assertTrue(recorder.interaction(60_000))
        recorder.frame(frame(2), 60_000)
        recorder.flush(61_000)
        assertEquals(listOf(0, 1), sent.map { it.index })
        assertEquals(sent[0].replayId, sent[1].replayId)
    }

    @Test
    fun anUnchangedPictureIsNotSentAgain() {
        recorder.interaction(0)
        recorder.frame(frame(1), 0)
        recorder.frame(frame(1), 1_000)
        recorder.flush(2_000)
        assertEquals(2, sent.single().events.size)
    }

    @Test
    fun aResizedWindowStartsAPageOfItsSize() {
        recorder.interaction(0)
        recorder.frame(frame(1), 0)
        recorder.frame(ReplayFrame(byteArrayOf(2), 50, 40), 1_000)
        recorder.flush(2_000)
        assertEquals(listOf(4, 2, 4, 2), sent.single().events.map { it.number("type") })
    }

    @Test
    fun aReplayAfterALongBreakStandsOnItsOwn() {
        recorder.interaction(0)
        recorder.frame(frame(1), 0)
        recorder.interaction(600_000)
        recorder.frame(frame(1), 600_000)
        recorder.flush(600_001)
        assertEquals(listOf(0, 0), sent.map { it.index })
        assertNotEquals(sent[0].replayId, sent[1].replayId)
        assertEquals(2, sent[1].events.size)
    }

    private fun frame(content: Byte) = ReplayFrame(byteArrayOf(content), 100, 80)

    private fun JsonObject.number(name: String) = getValue(name).jsonPrimitive.int
}
