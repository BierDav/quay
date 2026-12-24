package quay.tizen.telemetry

import System.DateTimeOffset
import System.Diagnostics.Stopwatch
import System.Threading.Monitor
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import quay.telemetry.ReplayFrame
import quay.telemetry.ReplayRecorder
import quay.telemetry.ReplaySegment

/** How long taking a picture may hold up a frame, which has 16.7 ms. */
const val PICTURE_LIMIT_MS = 15.0

/** [width] × [height] pixels from the top left, of four bytes each: red, green, blue, and one that means nothing. */
class ScreenPicture(val pixels: ByteArray, val width: Int, val height: Int)

/**
 * What draws the app tells the replays, and asks them. All on the thread that draws.
 *
 * Only Quay's pages for a profile that is signed in are ever recorded: before that the screen shows the code that signs the TV in, the
 * server's address and who has a profile here.
 */
class ScreenRecording internal constructor(private val recorder: () -> ScreenRecorder?) {
    private var pages = false

    /** The pages are on the screen from the next picture on, or no longer. */
    fun pagesShown(shown: Boolean) {
        pages = shown
        // Records them coming up, too.
        used()
    }

    /** Someone pressed a key, or typed. */
    fun used() {
        if (pages) recorder()?.used()
    }

    /** Whether what was drawn last may be recorded, and is to be. Asked with every frame: this also ends a recording. */
    fun isOn(): Boolean = recorder()?.isOn() == true && pages

    /** Where the next picture goes, [size] bytes; null while the last one is still in use. */
    fun buffer(size: Int): ByteArray? = recorder()?.buffer(size)

    /** [buffer] has the picture that the screen showed [agoMs] ago. Taking it held the thread that draws up for [heldUpMs] at most in a frame. */
    fun taken(width: Int, height: Int, agoMs: Long, heldUpMs: Double) {
        recorder()?.taken(width, height, agoMs, heldUpMs)
    }
}

/**
 * Makes session replays of pictures of the screen while someone uses the remote, and for some seconds after ([ReplayRecorder]).
 *
 * The TV scrolls just then, so this does little on the thread that draws. There is one picture at a time, and [encode] makes it small on
 * another thread. If taking them holds the drawing up too long all the same, there are no more in this run of the app.
 *
 * @param tooLongMs for one picture to hold up a frame; three such in a row end the recording
 * @param measured gets once how long the pictures took, and again if they took too long
 */
internal class ScreenRecorder(
    private val scope: CoroutineScope,
    private val encode: (ScreenPicture) -> ByteArray?,
    private val tooLongMs: Double,
    private val measured: (longestMs: Double, attributes: Map<String, Any>) -> Unit,
    private val send: (ReplaySegment) -> Unit,
) {
    private val lock = Any()
    private var recorder = newRecorder()
    private var pixels = ByteArray(0)

    @Volatile
    private var encoding = false

    @Volatile
    private var stopped = false

    /** The replay that has pictures, whose id the reports made meanwhile carry. */
    @Volatile
    var currentId: String? = null
        private set

    private var pictures = 0
    private var longestMs = 0.0
    private var slow = 0

    @Volatile
    private var encodeMs = 0.0

    private fun newRecorder() = ReplayRecorder(page = "quay://tv", send = send)

    fun used() {
        if (!stopped) locked { recorder.interaction(now()) }
    }

    fun isOn(): Boolean = !stopped && locked { recorder.wantsFrame(now()) }

    fun buffer(size: Int): ByteArray? {
        if (encoding) return null
        if (pixels.size != size) pixels = ByteArray(size)
        return pixels
    }

    fun taken(width: Int, height: Int, agoMs: Long, heldUpMs: Double) {
        if (!stopped) measure(heldUpMs)
        if (stopped) return
        val at = now() - agoMs
        val picture = ScreenPicture(pixels, width, height)
        encoding = true
        scope.launch {
            try {
                add(picture, at)
            } catch (
                @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
            ) {
                // The next one may work.
            } finally {
                encoding = false
            }
        }
    }

    private fun add(picture: ScreenPicture, at: Long) {
        val start = Stopwatch.GetTimestamp()
        val webp = encode(picture) ?: return
        val frame = ReplayFrame(webp, picture.width, picture.height)
        encodeMs = maxOf(encodeMs, Stopwatch.GetElapsedTime(start).TotalMilliseconds)
        locked {
            recorder.frame(frame, at)
            currentId = recorder.currentId
        }
    }

    /** Somebody else is signed in now: their replay is another one. */
    fun startOver() = locked {
        val going = recorder.wantsFrame(now())
        recorder.flush(now())
        recorder = newRecorder()
        currentId = null
        if (going) recorder.interaction(now())
    }

    private fun measure(heldUpMs: Double) {
        pictures++
        longestMs = maxOf(longestMs, heldUpMs)
        slow = if (heldUpMs > tooLongMs) slow + 1 else 0
        if (slow == TOO_OFTEN) {
            stopped = true
            locked { recorder.flush(now()) }
        }
        if (stopped || pictures == MEASURED) {
            measured(longestMs, mapOf("pictures" to pictures, "encode_ms" to encodeMs, "stopped" to stopped))
        }
    }

    /** The thread that draws and the one that encodes take turns; neither keeps the other for longer than a few objects take to make. */
    private fun <T> locked(action: () -> T): T {
        Monitor.Enter(lock)
        try {
            return action()
        } finally {
            Monitor.Exit(lock)
        }
    }

    private fun now(): Long = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()

    private companion object {
        const val TOO_OFTEN = 3

        /** After so many pictures, the first run on a TV tells how it does. */
        const val MEASURED = 20
    }
}
