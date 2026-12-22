package quay.tizen

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.svg.SvgDecoder
import okio.Path.Companion.toPath

/** How much decoded artwork stays in memory. Coil's default, a share of the device's memory, is too much for a TV app. */
private const val MEMORY_CACHE_BYTES = 32L * 1024 * 1024

/**
 * Loads the app's images: artwork, logos and avatars. [directory] is Quay's own folder for them; Coil's default is the
 * temporary folder, which may be in memory on a TV.
 *
 * Bitmaps the memory cache drops must not be closed: the screen may still draw them.
 */
internal fun installImageLoader(directory: String) = SingletonImageLoader.setSafe { imageLoader(it, directory) }

internal fun imageLoader(context: PlatformContext, directory: String): ImageLoader =
    ImageLoader.Builder(context)
        .components {
            // Coil finds these two by itself on the other platforms, but not on .NET.
            add(KtorNetworkFetcherFactory())
            add(SvgDecoder.Factory())
        }
        .memoryCache { MemoryCache.Builder().maxSizeBytes(MEMORY_CACHE_BYTES).build() }
        .diskCache { DiskCache.Builder().directory(directory.toPath()).build() }
        .build()
