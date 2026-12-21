package quay.ui.shared

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt

private const val BASE83 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz#$%*+,-.:;=?@[]^_{|}~"

/** BlurHash decodes in linear RGB. The first coefficient is the average colour in sRGB. */
internal fun decodeBlurHash(hash: String, width: Int, height: Int): IntArray? {
    if (hash.length !in 6..166 || width <= 0 || height <= 0) return null
    val digits = IntArray(hash.length) { BASE83.indexOf(hash[it]) }
    if (digits.any { it < 0 } || digits[0] > 80) return null
    val columns = digits[0] % 9 + 1
    val rows = digits[0] / 9 + 1
    val coefficients = decodeCoefficients(digits, columns * rows) ?: return null
    val horizontal = cosineTable(width, columns)
    val vertical = cosineTable(height, rows)
    return IntArray(width * height) { pixel ->
        val x = pixel % width
        val y = pixel / width
        var red = 0.0
        var green = 0.0
        var blue = 0.0
        for (row in 0 until rows) {
            for (column in 0 until columns) {
                val basis = horizontal[x * columns + column] * vertical[y * rows + row]
                val offset = (row * columns + column) * 3
                red += basis * coefficients[offset]
                green += basis * coefficients[offset + 1]
                blue += basis * coefficients[offset + 2]
            }
        }
        (0xFF shl 24) or (srgb(red) shl 16) or (srgb(green) shl 8) or srgb(blue)
    }
}

private fun decodeCoefficients(digits: IntArray, count: Int): DoubleArray? {
    if (digits.size != 4 + 2 * count) return null
    val maximum = (digits[1] + 1) / 166.0
    val dc = ((digits[2] * 83 + digits[3]) * 83 + digits[4]) * 83 + digits[5]
    if (dc > 0xFFFFFF) return null
    val coefficients = DoubleArray(count * 3)
    for (channel in 0..2) {
        val value = ((dc shr (16 - 8 * channel)) and 255) / 255.0
        coefficients[channel] = if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
    }
    for (index in 1 until count) {
        val offset = 4 + index * 2
        var packed = digits[offset] * 83 + digits[offset + 1]
        if (packed >= 19 * 19 * 19) return null
        for (channel in 2 downTo 0) {
            val value = (packed % 19 - 9) / 9.0
            coefficients[index * 3 + channel] = value * abs(value) * maximum
            packed /= 19
        }
    }
    return coefficients
}

private fun cosineTable(size: Int, components: Int) = DoubleArray(size * components) {
    cos(PI * (it / components) * (it % components) / size)
}

private fun srgb(linear: Double): Int {
    val value = linear.coerceIn(0.0, 1.0)
    val encoded = if (value <= 0.0031308) value * 12.92 else 1.055 * value.pow(1.0 / 2.4) - 0.055
    return (encoded * 255).roundToInt()
}

/** The worker uses 3×4 components for portraits and 4×3 for landscape artwork. */
internal fun blurHashBitmap(hash: String): ImageBitmap? {
    val portrait = hash.firstOrNull() == 'T'
    val width = if (portrait) 20 else 32
    val height = if (portrait) 32 else 18
    val pixels = decodeBlurHash(hash, width, height) ?: return null
    val bitmap = ImageBitmap(width, height)
    val canvas = Canvas(bitmap)
    val paint = Paint().apply { isAntiAlias = false }
    pixels.forEachIndexed { index, argb ->
        val x = (index % width).toFloat()
        val y = (index / width).toFloat()
        paint.color = Color(argb)
        canvas.drawRect(x, y, x + 1f, y + 1f, paint)
    }
    return bitmap
}
