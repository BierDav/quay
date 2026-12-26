package quay.tizen

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.svg.SvgDecoder
import okio.Path.Companion.toPath
import org.jetbrains.skia.impl.NativeReleaseQueue

/** How much decoded artwork stays in memory. Coil's default, a share of the device's memory, is too much for a TV app. */
private const val MEMORY_CACHE_BYTES = 32L * 1024 * 1024

/**
 * The least time between two garbage collections that new bitmaps start. Skia's default, 250 ms, took up to a quarter more
 * processor time with a heap of 50 to 100 MB on Linux x64. Like [MEMORY_CACHE_BYTES], to be measured on a TV: on Linux, 8 MB
 * instead of 32 saved the most memory of all settings.
 */
private const val BITMAP_COLLECT_INTERVAL_MS = 1000L

/**
 * Loads the app's images: artwork, logos and avatars. Once, when the app starts. [directory] is Quay's own folder for them; Coil's default is the
 * temporary folder, which may be in memory on a TV. Needs Skia's native library.
 *
 * Bitmaps the memory cache drops must not be closed: the screen may still draw them.
 */
fun installImageLoader(directory: String) {
    NativeReleaseQueue.minPixelCollectIntervalMillis = BITMAP_COLLECT_INTERVAL_MS
    SingletonImageLoader.setSafe { imageLoader(it, directory) }
}

/** For when the TV runs out of memory. What the screen shows stays. */
fun emptyImageCache() {
    SingletonImageLoader.get(PlatformContext.INSTANCE).memoryCache?.clear()
}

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
