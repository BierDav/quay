package io.github.bierdav.quay

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.Allocation
import androidx.media3.test.utils.FakeTimeline
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [phoneLoadControl]: how much of a stream the phone's player holds in memory. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [ROBOLECTRIC_SDK], application = Application::class)
class PhoneLoadControlTest {
    @Test
    fun `the buffer is a quarter of the heap, within ExoPlayer's own bounds`() {
        assertEquals(48 * MIB, playerBufferBytes(192L * MIB), "an emulator's 192 MB heap")
        assertEquals(
            DefaultLoadControl.DEFAULT_VIDEO_BUFFER_SIZE + DefaultLoadControl.DEFAULT_AUDIO_BUFFER_SIZE,
            playerBufferBytes(4096L * MIB),
            "a large heap still gets no more than ExoPlayer's budget for video and audio",
        )
        assertEquals(DefaultLoadControl.DEFAULT_MIN_BUFFER_SIZE, playerBufferBytes(32L * MIB), "a tiny heap")
    }

    @Test
    fun `stops loading once a fast high-bitrate stream filled a quarter of a 192 MB heap`() {
        val control = phoneLoadControl(maxHeapBytes = 192L * MIB)
        val player = PlayerId.UNSET
        control.onPrepared(player)
        val allocator = control.getAllocator(player)
        assertEquals(0, control.getBackBufferDurationUs(player), "what was played does not hold the budget")

        // A 15 Mbit/s video, as fast as the stream cache's disk serves it: 48 MB are 27 seconds of it, short of the
        // 50 ExoPlayer buffers by time, and its default budget would hold 144 MB.
        val held = mutableListOf<Allocation>()
        var bufferedUs = 0L
        while (control.shouldContinueLoading(parameters(player, bufferedUs))) {
            held += allocator.allocate()
            bufferedUs =
                held.size.toLong() * allocator.individualAllocationLength * BITS_PER_BYTE * C.MICROS_PER_SECOND /
                BITRATE
            assertTrue(held.size * allocator.individualAllocationLength.toLong() <= 64L * MIB, "it stopped loading")
        }

        assertEquals(48 * MIB, allocator.totalBytesAllocated, "it held exactly its budget")
        assertTrue(bufferedUs < DefaultLoadControl.DEFAULT_MAX_BUFFER_MS * 1_000L, "the bytes, not the time, ended it")

        // As playback reads what it holds, it loads ahead again.
        allocator.release(held.removeAt(0))
        assertFalse(allocator.totalBytesAllocated >= 48 * MIB)
        assertTrue(control.shouldContinueLoading(parameters(player, bufferedUs)))
        held.forEach(allocator::release)
    }

    /** A stream from the server: ExoPlayer applies its rules for streaming to it, not those for local files. */
    private val timeline = FakeTimeline(
        FakeTimeline.TimelineWindowDefinition.Builder()
            .setMediaItem(MediaItem.fromUri("https://quay.example/v1/stream/video/master.m3u8"))
            .build(),
    )

    private fun parameters(player: PlayerId, bufferedUs: Long) = LoadControl.Parameters(
        player,
        timeline,
        MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0)),
        0L,
        bufferedUs,
        1f,
        true,
        false,
        C.TIME_UNSET,
        C.TIME_UNSET,
    )

    private companion object {
        const val MIB = 1024 * 1024
        const val BITRATE = 15_000_000L
        const val BITS_PER_BYTE = 8L
    }
}
