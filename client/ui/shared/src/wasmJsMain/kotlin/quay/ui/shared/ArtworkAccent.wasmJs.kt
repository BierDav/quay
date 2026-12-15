package quay.ui.shared

import androidx.compose.ui.graphics.Color
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap

internal actual suspend fun loadArtworkAccentColor(context: PlatformContext, url: String): Color? {
    val request = ImageRequest.Builder(context).data(url).size(64, 64).build()
    val bitmap = (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image?.toBitmap()
        ?: return null
    return accentColorFromPixels(bitmap.width, bitmap.height) { x, y -> bitmap.getColor(x, y) }
}
