package quay.tizen

import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import quay.tizen.telemetry.ScreenPicture

private const val BYTES_PER_PIXEL = 4

/** As the Mac app's replays: texts can be read, and a page has some 20 KB. */
private const val QUALITY = 45

/** [picture] as WebP, on any thread. Where the TV's video shows, nothing is drawn, and the picture is black. */
fun webp(picture: ScreenPicture): ByteArray? {
    val info = ImageInfo(picture.width, picture.height, ColorType.RGBA_8888, ColorAlphaType.OPAQUE)
    val image = Image.makeRaster(info, picture.pixels, picture.width * BYTES_PER_PIXEL)
    try {
        val data = image.encodeToData(EncodedImageFormat.WEBP, QUALITY) ?: return null
        try {
            return data.bytes
        } finally {
            data.close()
        }
    } finally {
        image.close()
    }
}
