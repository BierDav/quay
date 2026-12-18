package quay.ui.shared.screens

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

internal actual fun logoBitmap(pixels: IntArray, width: Int, height: Int): ImageBitmap {
    val rgba = ByteArray(pixels.size * 4)
    for (index in pixels.indices) {
        val argb = pixels[index]
        val offset = index * 4
        rgba[offset] = (argb ushr 16).toByte()
        rgba[offset + 1] = (argb ushr 8).toByte()
        rgba[offset + 2] = argb.toByte()
        rgba[offset + 3] = (argb ushr 24).toByte()
    }
    val bitmap = Bitmap()
    check(bitmap.installPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL), rgba, width * 4))
    return bitmap.setImmutable().asComposeImageBitmap()
}
