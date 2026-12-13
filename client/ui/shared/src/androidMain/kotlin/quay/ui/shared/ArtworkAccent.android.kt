package quay.ui.shared

import androidx.compose.ui.graphics.Color
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal actual suspend fun loadArtworkAccentColor(context: PlatformContext, url: String): Color? =
    withContext(Dispatchers.IO) {
        val request = ImageRequest.Builder(context).data(url).size(64, 64).allowHardware(false).build()
        val bitmap = (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image?.toBitmap()
            ?: return@withContext null
        accentColorFromPixels(bitmap.width, bitmap.height) { x, y -> bitmap.getPixel(x, y) }
    }
