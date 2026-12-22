import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.unit.dp
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.NetworkFetcher
import coil3.svg.SvgDecoder
import org.jetbrains.skia.impl.NativeReleaseQueue
import quay.tizen.installImageLoader

/** What works of the TV's UI without a window. Decoding needs Skia's native library, which this test doesn't have. */
fun main() {
    icons()
    images()
}

private fun images() {
    installImageLoader("/quay/images")
    check(NativeReleaseQueue.minPixelCollectIntervalMillis == 1000L) { "collects bitmaps too often" }
    val images = SingletonImageLoader.get(PlatformContext.INSTANCE)
    check(images.memoryCache?.maxSize == 32L * 1024 * 1024) { "the memory cache holds ${images.memoryCache?.maxSize}" }
    check(images.diskCache?.directory?.toString() == "/quay/images") { "images are in ${images.diskCache?.directory}" }
    check(images.components.fetcherFactories.any { it.first is NetworkFetcher.Factory }) { "loads nothing over the network" }
    check(images.components.decoderFactories.any { it is SvgDecoder.Factory }) { "shows no SVG" }
    println("image loader")
}

private fun icons() {
    for ((name, icon) in allIcons) {
        val paths = icon.root.filterIsInstance<VectorPath>()
        check(paths.isNotEmpty() && paths.all { it.pathData.isNotEmpty() }) { "$name is empty" }
        check(icon.defaultWidth == 24.dp && icon.viewportWidth == 24f) { "$name is ${icon.defaultWidth} wide" }
        check(icon.autoMirror == name.startsWith("automirrored.")) { "$name: autoMirror is ${icon.autoMirror}" }
        val own = icon.name.lowercase().replace(".", "")
        check(own == name.lowercase().replace(".", "")) { "$name is called ${icon.name}" }
    }
    println("${allIcons.size} icons")
}
