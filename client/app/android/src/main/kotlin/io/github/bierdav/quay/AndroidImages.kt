package io.github.bierdav.quay

import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import okio.Path.Companion.toOkioPath
import java.io.File

/** How much artwork Quay keeps on disk: posters and backdrops of a large library, many times over. */
private const val IMAGE_CACHE_BYTES = 512L * 1024 * 1024

/**
 * Keeps every image the app shows (artwork, logos, avatars) on disk, so it shows again without the network. Coil's
 * default, in the same folder (the app's cache, as Android's temporary folder), keeps only a sliver of the disk
 * (2%, at most 250 MB) and drops artwork a library soon outgrows.
 */
internal fun installImageCache(context: Context) {
    val directory = File(context.cacheDir, "coil3_disk_cache")
    SingletonImageLoader.setSafe { platformContext ->
        ImageLoader.Builder(platformContext)
            .diskCache {
                DiskCache.Builder()
                    .directory(directory.toOkioPath())
                    .maxSizeBytes(IMAGE_CACHE_BYTES)
                    .build()
            }
            .build()
    }
}
