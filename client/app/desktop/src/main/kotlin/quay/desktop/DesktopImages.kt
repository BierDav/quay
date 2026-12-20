package quay.desktop

import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import okio.Path.Companion.toOkioPath
import java.io.File

/** How much artwork Quay keeps on disk: posters and backdrops of a large library, many times over. */
private const val IMAGE_CACHE_BYTES = 512L * 1024 * 1024

/**
 * Keeps every image the app shows (artwork, logos, avatars) in Quay's own folder of the user's caches, so it shows
 * again without the network. Coil's default keeps them in the system's temporary folder, which macOS empties after
 * a few days, and in at most 2% of the disk.
 */
internal fun installImageCache() {
    val directory = File(System.getProperty("user.home").orEmpty(), "Library/Caches/Quay/images")
    SingletonImageLoader.setSafe { context ->
        ImageLoader.Builder(context)
            .diskCache {
                DiskCache.Builder()
                    .directory(directory.toOkioPath())
                    .maxSizeBytes(IMAGE_CACHE_BYTES)
                    .build()
            }
            .build()
    }
}
