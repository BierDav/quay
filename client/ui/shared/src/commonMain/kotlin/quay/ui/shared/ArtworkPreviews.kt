package quay.ui.shared

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import quay.data.repository.ArtworkRepository
import quay.data.sync.ProfileSyncStore
import kotlin.math.roundToInt

/** Scoped to one open library. Only the UI dispatcher accesses the bounded bitmap cache. */
internal class ArtworkPreviews(private val lookup: suspend (String) -> String?) {
    private val bitmaps = linkedMapOf<String, ImageBitmap>()

    fun cached(path: String): ImageBitmap? = bitmaps[path]

    suspend fun load(path: String): ImageBitmap? {
        cached(path)?.let { return it }
        val hash = lookup(path) ?: return null
        val bitmap = withContext(Dispatchers.Default) { blurHashBitmap(hash) } ?: return null
        if (bitmaps.size >= 128) bitmaps.remove(bitmaps.keys.first())
        bitmaps[path] = bitmap
        return bitmap
    }
}

@Suppress("CompositionLocalAllowlist") // Shared by the library, player and TV artwork in one profile.
internal val LocalArtwork = staticCompositionLocalOf<ArtworkPreviews?> { null }

@Composable
internal fun rememberArtwork(store: ProfileSyncStore): ArtworkPreviews = remember(store) {
    val repository = ArtworkRepository(store.session.database, IoDispatcher)
    ArtworkPreviews { path -> repository.watchPlaceholder(path).first { it != null } }
}

@Composable
fun ProvideArtwork(store: ProfileSyncStore, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalArtwork provides rememberArtwork(store), content = content)
}

@Composable
internal fun rememberArtworkPreview(model: String?): Painter? {
    val previews = LocalArtwork.current ?: return null
    if (model == null || !model.startsWith("https://")) return null
    val path = remember(model) {
        if (model.startsWith("https://image.tmdb.org/t/p/")) model.substring(model.lastIndexOf('/')) else model
    }
    var bitmap by remember(previews, path) { mutableStateOf(previews.cached(path)) }
    LaunchedEffect(previews, path) {
        if (bitmap == null) bitmap = previews.load(path)
    }
    return remember(bitmap) { bitmap?.let { BitmapPainter(it) } }
}

/**
 * Keep the preview behind Coil so a hash arriving during a request can still appear and fade into the image. Without
 * either, [fallback] shows, in [fallbackTint] when it is an icon.
 */
@Composable
fun ArtworkImage(
    model: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.Center,
    contentScale: ContentScale = ContentScale.Crop,
    alpha: Float = 1f,
    fallback: Painter? = null,
    fallbackTint: Color = Color.Unspecified,
) {
    val context = LocalPlatformContext.current
    val request = remember(context, model) { ImageRequest.Builder(context).data(model).crossfade(220).build() }
    var loaded by remember(model) { mutableStateOf(false) }
    var failed by remember(model) { mutableStateOf(false) }
    val preview = if (loaded || failed) null else rememberArtworkPreview(model)
    var backing by remember(model) { mutableStateOf(preview ?: fallback) }
    LaunchedEffect(preview, loaded, fallback) {
        if (!loaded) {
            backing = preview ?: fallback
        } else if (backing != null) {
            kotlinx.coroutines.delay(220)
            backing = null
        }
    }
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        modifier = modifier.drawBehind {
            val painter = backing ?: return@drawBehind
            if (size.isEmpty()) return@drawBehind
            val source = painter.intrinsicSize
            val scale = contentScale.computeScaleFactor(source, size)
            val target = Size(source.width * scale.scaleX, source.height * scale.scaleY)
            val offset = alignment.align(
                IntSize(target.width.roundToInt(), target.height.roundToInt()),
                IntSize(size.width.roundToInt(), size.height.roundToInt()),
                layoutDirection,
            )
            val tint = if (painter === fallback && fallbackTint.isSpecified) ColorFilter.tint(fallbackTint) else null
            clipRect {
                translate(offset.x.toFloat(), offset.y.toFloat()) { with(painter) { draw(target, alpha, tint) } }
            }
        },
        alignment = alignment,
        contentScale = contentScale,
        alpha = alpha,
        onSuccess = { loaded = true },
        onError = { if (fallback != null) failed = true },
    )
}
