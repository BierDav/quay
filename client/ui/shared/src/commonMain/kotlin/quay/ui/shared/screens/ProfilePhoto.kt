package quay.ui.shared.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import coil3.compose.AsyncImage
import coil3.decode.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import quay.ui.shared.blurHashBitmap

private const val PREVIEW_FADE_MS = 250
private const val PHOTO_FADE_MS = 500

private enum class PhotoState { LOADING, LOADED, LOADED_AT_ONCE, FAILED }

/**
 * [profile]'s photo, filling a square. Its [initial] stands in until there is something to see: the photo's BlurHash
 * fades in over it as soon as it is decoded, and the photo over that once it loaded. Without a photo, or when it can't
 * be loaded, the initial stays.
 */
@Composable
fun ProfilePhoto(profile: ProfileChoice, modifier: Modifier = Modifier, initial: @Composable (String) -> Unit) {
    Box(modifier, contentAlignment = Alignment.Center) {
        key(profile.avatarUrl) {
            var state by remember { mutableStateOf(PhotoState.LOADING) }
            val hash = profile.avatarBlurHash
            val preview by produceState<ImageBitmap?>(null, hash) {
                value = hash?.let { withContext(Dispatchers.Default) { blurHashBitmap(it) } }
            }
            val previewFade = animateFloatAsState(
                if (preview != null && state != PhotoState.FAILED) 1f else 0f,
                tween(PREVIEW_FADE_MS),
                label = "profile-preview",
            )
            val photoFade = animateFloatAsState(
                if (state == PhotoState.LOADED || state == PhotoState.LOADED_AT_ONCE) 1f else 0f,
                if (state == PhotoState.LOADED_AT_ONCE) snap() else tween(PHOTO_FADE_MS),
                label = "profile-photo",
            )
            // Each layer stays whole under the one fading in over it, so nothing behind them shines through, and goes
            // once covered: a photo may be transparent.
            Box(
                Modifier
                    .graphicsLayer { alpha = if (previewFade.value < 1f && photoFade.value < 1f) 1f else 0f }
                    .clearAndSetSemantics {},
            ) { initial(profile.name.trim().firstOrNull()?.uppercase() ?: "?") }
            preview?.let {
                Image(
                    bitmap = it,
                    contentDescription = null,
                    // The hash spans the whole photo, whatever the bitmap's shape.
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize()
                        .graphicsLayer { alpha = if (photoFade.value < 1f) previewFade.value else 0f },
                )
            }
            profile.avatarUrl?.let { url ->
                AsyncImage(
                    model = url,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    onSuccess = {
                        val cached = it.result.dataSource == DataSource.MEMORY_CACHE
                        state = if (cached) PhotoState.LOADED_AT_ONCE else PhotoState.LOADED
                    },
                    onError = { state = PhotoState.FAILED },
                    modifier = Modifier.fillMaxSize().graphicsLayer { alpha = photoFade.value },
                )
            }
        }
    }
}
