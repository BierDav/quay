package io.github.bierdav.quay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.exp

@androidx.annotation.OptIn(UnstableApi::class)
internal fun PlayerView.createPhoneVideoGlow(): PhoneVideoGlow? {
    val video = videoSurfaceView?.takeIf { it is TextureView || it is SurfaceView } ?: return null
    val shutter = findViewById<View>(androidx.media3.ui.R.id.exo_shutter)
    return PhoneVideoGlow(video, shutter)
}

/** Copies what the surface shows into [target], HDR in SDR colours. Android reads it on the calling thread. */
private suspend fun SurfaceView.copyInto(target: Bitmap): Boolean {
    val surface = holder.surface
    return withContext(Dispatchers.Default) {
        suspendCancellableCoroutine { copied ->
            try {
                PixelCopy.request(
                    surface,
                    target,
                    { result -> copied.resume(result == PixelCopy.SUCCESS) },
                    Handler(Looper.getMainLooper()),
                )
            } catch (_: IllegalArgumentException) {
                // The surface went away, as when the player closes.
                copied.resume(false)
            }
        }
    }
}

/**
 * YouTube-style Ambient Mode backdrop: samples the playing video into a tiny low-res grid,
 * gradually crossfades colors over time (~1.4s exponential smoothing at 30 fps), and renders
 * a soft edge-to-edge glow behind the entire viewport (including corners).
 */
internal class PhoneVideoGlow(private val video: View, private val shutter: View?) : View(video.context) {
    private val sample = Bitmap.createBitmap(SAMPLE_WIDTH, SAMPLE_HEIGHT, Bitmap.Config.ARGB_8888)
    private val display = Bitmap.createBitmap(SAMPLE_WIDTH, SAMPLE_HEIGHT, Bitmap.Config.ARGB_8888)
    private val samplePixels = IntArray(SAMPLE_WIDTH * SAMPLE_HEIGHT)
    private val targetR = FloatArray(samplePixels.size)
    private val targetG = FloatArray(samplePixels.size)
    private val targetB = FloatArray(samplePixels.size)
    private val currentR = FloatArray(samplePixels.size)
    private val currentG = FloatArray(samplePixels.size)
    private val currentB = FloatArray(samplePixels.size)
    private val displayPixels = IntArray(samplePixels.size)
    private val fullBounds = RectF()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val vignettePaint = Paint()
    private var hasTarget = false
    private var hasRendered = false
    private var lastW = 0
    private var lastH = 0

    suspend fun sampleWhilePlaying(enabled: Boolean, playing: Boolean) {
        if (!enabled) {
            clear()
            return
        }
        if (!playing) {
            delay(180)
            captureFrame()
            stepSmooth(dtSeconds = 10f)
            return
        }
        var elapsedSinceCaptureMs = CAPTURE_INTERVAL_MS
        while (true) {
            if (elapsedSinceCaptureMs >= CAPTURE_INTERVAL_MS) {
                captureFrame()
                elapsedSinceCaptureMs = 0L
            }
            stepSmooth(dtSeconds = FRAME_INTERVAL_MS / 1000f)
            delay(FRAME_INTERVAL_MS)
            elapsedSinceCaptureMs += FRAME_INTERVAL_MS
        }
    }

    private fun clear() {
        if (!hasTarget && !hasRendered) return
        hasTarget = false
        hasRendered = false
        invalidate()
    }

    private suspend fun captureFrame() {
        if (!isShown || shutter?.visibility == VISIBLE || !copyVideo()) {
            clear()
            return
        }
        sample.getPixels(samplePixels, 0, SAMPLE_WIDTH, 0, 0, SAMPLE_WIDTH, SAMPLE_HEIGHT)
        for (i in samplePixels.indices) {
            val pixel = samplePixels[i]
            val r = Color.red(pixel).toFloat()
            val g = Color.green(pixel).toFloat()
            val b = Color.blue(pixel).toFloat()
            // Slightly boost chroma and soften luminance so the ambient glow feels rich like YouTube's.
            val luma = 0.299f * r + 0.587f * g + 0.114f * b
            targetR[i] = (luma + (r - luma) * 1.25f).coerceIn(0f, 255f) * AMBIENT_GAIN
            targetG[i] = (luma + (g - luma) * 1.25f).coerceIn(0f, 255f) * AMBIENT_GAIN
            targetB[i] = (luma + (b - luma) * 1.25f).coerceIn(0f, 255f) * AMBIENT_GAIN
        }
        if (!hasTarget) {
            targetR.copyInto(currentR)
            targetG.copyInto(currentG)
            targetB.copyInto(currentB)
            hasTarget = true
        }
    }

    /** Shrinks the picture on screen into [sample]; false when there is none, or the device won't say. */
    private suspend fun copyVideo(): Boolean = when (video) {
        is TextureView -> video.isAvailable.also { if (it) video.getBitmap(sample) }
        is SurfaceView -> video.copyInto(sample)
        else -> false
    }

    private fun stepSmooth(dtSeconds: Float) {
        if (!hasTarget) return
        val blend = (1f - exp(-dtSeconds / SMOOTH_TAU_SECONDS)).coerceIn(0f, 1f)
        for (i in displayPixels.indices) {
            currentR[i] += (targetR[i] - currentR[i]) * blend
            currentG[i] += (targetG[i] - currentG[i]) * blend
            currentB[i] += (targetB[i] - currentB[i]) * blend
            displayPixels[i] = Color.rgb(
                currentR[i].toInt().coerceIn(0, 255),
                currentG[i].toInt().coerceIn(0, 255),
                currentB[i].toInt().coerceIn(0, 255),
            )
        }
        display.setPixels(displayPixels, 0, SAMPLE_WIDTH, 0, 0, SAMPLE_WIDTH, SAMPLE_HEIGHT)
        hasRendered = true
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasRendered || shutter?.visibility == VISIBLE) return
        if (width <= 0 || height <= 0) return
        if (width != lastW || height != lastH) {
            lastW = width
            lastH = height
            fullBounds.set(0f, 0f, width.toFloat(), height.toFloat())
            val radius = maxOf(width, height) * 0.72f
            vignettePaint.shader = RadialGradient(
                width / 2f,
                height / 2f,
                radius,
                intArrayOf(Color.TRANSPARENT, Color.argb(115, 0, 0, 0), Color.argb(195, 0, 0, 0)),
                floatArrayOf(0.35f, 0.78f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawBitmap(display, null, fullBounds, bitmapPaint)
        canvas.drawRect(fullBounds, vignettePaint)
    }

    private companion object {
        const val SAMPLE_WIDTH = 16
        const val SAMPLE_HEIGHT = 9
        const val CAPTURE_INTERVAL_MS = 220L
        const val FRAME_INTERVAL_MS = 33L
        const val SMOOTH_TAU_SECONDS = 1.4f
        const val AMBIENT_GAIN = 0.72f
    }
}
