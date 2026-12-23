package quay.ui.shared.connect

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.IRect
import org.jetbrains.skia.Image
import quay.api.connect.ConnectEvent
import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.ConnectPlayback
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.PROFILE
import quay.ui.shared.ProvideArtwork
import quay.ui.shared.SHOW
import quay.ui.shared.episodeId
import quay.ui.shared.episodeVideo
import quay.ui.shared.seed
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.useFakeArtwork
import quay.ui.theme.QuayTheme
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Instant
import coil3.Image as CoilImage

/**
 * The cover's place in the bar while there is no picture for it, over a real library: a show plays on another device,
 * paused a quarter in, so the played part of the bar's fill lies behind the whole cover.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ConnectCoverTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private val out = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }
    private val t0 = Instant.parse("2026-12-15T20:00:00Z")
    private val requests = AtomicInteger()

    private val episode = ConnectPlayback(
        durationSeconds = 3000.0,
        paused = true,
        positionSeconds = 750.0,
        title = "Test Show",
        subtitle = "S01E02",
        titleId = SHOW,
        videoId = episodeVideo(2),
        episodeId = episodeId(2),
    )

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dbDir = Files.createTempDirectory("quay-cover-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = openStore()
    }

    @AfterTest
    fun tearDown() = runBlocking {
        SingletonImageLoader.reset()
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun openStore() = runBlocking {
        ProfileSyncStore.openLocal(
            ProfileId(PROFILE),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
    }

    private fun sql(statement: String) = runBlocking { store.powerSync.execute(statement) }

    /** The library as synced: its rows, and PowerSync's note of a first sync that is through, read as it opens. */
    private fun synced(backdrop: String? = null) = runBlocking {
        seed(store)
        if (backdrop != null) sql("UPDATE titles SET backdrop = '$backdrop'")
        sql("INSERT INTO ps_sync_state (priority, last_synced_at) VALUES (2147483647, unixepoch())")
        store.close()
        store = openStore()
        check(store.powerSync.currentStatus.hasSynced == true) { "the store doesn't count as synced" }
    }

    /** Answers every request for a picture with [fetch], and counts it in [requests]. */
    @OptIn(DelicateCoilApi::class)
    private fun useArtwork(fetch: suspend () -> FetchResult) = SingletonImageLoader.setUnsafe(
        ImageLoader.Builder(PlatformContext.INSTANCE)
            .components {
                add(
                    Fetcher.Factory<Uri> { _, _, _ ->
                        Fetcher {
                            requests.incrementAndGet()
                            fetch()
                        }
                    },
                )
            }
            .build(),
    )

    @Test
    fun `while the library's first sync runs the cover's place shimmers`() = bar {
        settle()
        assertPlace(icon = false)
        assertShimmers()
        capture("cover-syncing")
    }

    @Test
    fun `a title that syncs after it was asked for still gets its cover`() {
        useFakeArtwork()
        bar {
            settle()
            syncTitle()
            awaitPicture()
            capture("cover-loaded")
        }
    }

    @Test
    fun `while the picture loads and no blurhash is known the cover's place shimmers`() {
        synced(backdrop = "/backdrop.jpg")
        useArtwork { awaitCancellation() }
        bar {
            awaitRequest()
            capture("cover-loading")
            assertPlace(icon = false)
            assertShimmers()
        }
    }

    @Test
    fun `a blurhash takes the place while the picture loads`() {
        synced(backdrop = "/backdrop.jpg")
        syncBlurhash()
        useArtwork { awaitCancellation() }
        bar {
            awaitPicture()
            capture("cover-blurhash")
        }
    }

    @Test
    fun `a first sync that never ends leaves a tile with an icon, and a title that comes after all its cover`() {
        useFakeArtwork()
        bar {
            assertGivesUp()
            capture("cover-sync-never-ends")
            syncTitle()
            awaitPicture()
        }
    }

    @Test
    fun `a request that never answers leaves a tile with an icon, and a blurhash that comes after all shows`() {
        synced(backdrop = "/backdrop.jpg")
        useArtwork { awaitCancellation() }
        bar {
            awaitRequest()
            assertGivesUp()
            capture("cover-request-never-answers")
            syncBlurhash()
            awaitPicture()
        }
    }

    @Test
    fun `a picture that arrives after the wait replaces the icon`() {
        synced(backdrop = "/backdrop.jpg")
        val arrives = CompletableDeferred<Unit>()
        useArtwork {
            arrives.await()
            ImageFetchResult(mosaic(), false, DataSource.NETWORK)
        }
        bar {
            awaitRequest()
            assertGivesUp()
            arrives.complete(Unit)
            awaitPicture()
        }
    }

    @Test
    fun `the wait goes on through position updates and starts again with another episode`() = bar { shown ->
        repeat(WAIT_SECONDS) { second ->
            shown.play(episode.copy(positionSeconds = episode.positionSeconds + second))
            mainClock.advanceTimeBy(1_000)
        }
        settle()
        assertPlace(icon = true)

        shown.play(episode.copy(episodeId = episodeId(3), videoId = episodeVideo(3)))
        settle()
        assertPlace(icon = false)
        assertGivesUp()
    }

    @Test
    fun `a library that can't answer costs the cover, not the app`() {
        synced(backdrop = "/backdrop.jpg")
        sql("DROP TABLE quay_titles")
        bar {
            awaitIcon()
            assertPlace(icon = true)
        }
    }

    @Test
    fun `a profile that closes under the bar leaves its cover alone`() {
        synced(backdrop = "/backdrop.jpg")
        useFakeArtwork()
        bar { shown ->
            awaitPicture()
            runBlocking { store.close() }
            shown.play(episode.copy(episodeId = episodeId(3), videoId = episodeVideo(3)))
            // Nothing tells that the query was cancelled, so this gives it time to do harm.
            repeat(20) { frame() }
            settle()
            assertTrue(showsPicture(), "the cover went")
        }
    }

    @Test
    fun `a picture that fails to load leaves a tile with an icon`() {
        synced(backdrop = "/backdrop.jpg")
        useArtwork { throw IOException("offline") }
        bar {
            awaitIcon()
            capture("cover-failed")
            assertPlace(icon = true)
        }
    }

    @Test
    fun `a title without artwork leaves a tile with an icon`() {
        synced()
        bar {
            awaitIcon()
            capture("cover-no-artwork")
            assertPlace(icon = true)
        }
    }

    @Test
    fun `a title that isn't in the synced library leaves a tile with an icon`() {
        synced(backdrop = "/backdrop.jpg")
        useFakeArtwork()
        bar(playback = episode.copy(titleId = "gone", episodeId = null, videoId = "gone")) {
            awaitIcon()
            capture("cover-unknown-title")
            assertPlace(icon = true)
        }
    }

    @Test
    fun `an episode that plays before its video has synced still has its show's cover`() {
        synced(backdrop = "/backdrop.jpg")
        sql("DELETE FROM videos WHERE id = '${episode.videoId}'")
        useFakeArtwork()
        bar { awaitPicture() }
    }

    @Test
    fun `an episode's still stands in for a show without a backdrop`() {
        synced()
        sql("UPDATE episodes SET still = '/still.jpg' WHERE id = '${episode.episodeId}'")
        useFakeArtwork()
        bar { awaitPicture() }
    }

    @Test
    fun `on a TV the cover's place keeps still`() {
        synced(backdrop = "/backdrop.jpg")
        useArtwork { awaitCancellation() }
        bar(tv = true) {
            awaitRequest()
            assertPlace(icon = false)
            val before = coverPixels()
            repeat(SWEEP_STEPS) {
                mainClock.advanceTimeBy(SWEEP_MS / SWEEP_STEPS)
                assertEquals(before, coverPixels(), "the tile moved")
            }
        }
    }

    @Test
    fun `the open bar shows only its arrow over a missing cover`() {
        synced(backdrop = "/backdrop.jpg")
        useArtwork { awaitCancellation() }
        val coming = openCover("cover-open-loading") { awaitRequest() }
        sql("UPDATE titles SET backdrop = NULL")
        val missing = openCover("cover-open-no-artwork") { awaitIcon() }
        assertEquals(coming, missing, "something else shows under the arrow")
    }

    /** The cover's place once the bar, [ready] first, has opened; as on a TV, so no shimmer passes under the arrow. */
    private fun openCover(name: String, ready: ComposeUiTest.() -> Unit): List<Color> {
        var pixels = emptyList<Color>()
        bar(tv = true, height = 500) { shown ->
            ready()
            shown.host.expand()
            await("the arrow") {
                onAllNodesWithTag(HINT_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            mainClock.advanceTimeBy(OPEN_MS)
            capture(name)
            pixels = coverPixels()
        }
        return pixels
    }

    @Test
    fun `with nothing playing the device's icon stands on the plain place as before`() {
        synced(backdrop = "/backdrop.jpg")
        bar(playback = null) {
            awaitIcon()
            capture("cover-idle")
            assertTrue(contrastOf(coverTile(), QUIET_FILL) < 1.05, "the idle tile changed: ${coverTile()}")
        }
    }

    /** The bar on screen: its [host], and what the TV reports next. */
    private class Shown(val host: ConnectHost, val play: (ConnectPlayback) -> Unit)

    /**
     * The bar as the web app's window shows it, with [playback] on the TV (null: nothing plays). The test's clock
     * stands still but for what the test runs, so that the shimmer plays and the wait for a cover is the test's.
     */
    private fun bar(
        playback: ConnectPlayback? = episode,
        tv: Boolean = false,
        height: Int = 120,
        checks: ComposeUiTest.(Shown) -> Unit,
    ) = runDesktopComposeUiTest(WIDTH * SCALE, height * SCALE) {
        mainClock.autoAdvance = false
        val server = FakeConnectServer()
        val connect = QuayConnect(
            ConnectIdentity("web", "Browser", ConnectDevice.Kind.WEB),
            server,
            scope,
            store = InMemoryConnectDeviceStore("tv"),
        )
        val host = ConnectHost(connect)
        connect.start()
        server.events.trySend(ConnectEvent.Online)
        fun report(playback: ConnectPlayback?) {
            val screen = ConnectDevice(
                active = playback != null,
                canPlay = true,
                connectedAt = t0,
                id = "tv",
                kind = ConnectDevice.Kind.TV,
                name = "Living room",
                updatedAt = t0,
                playback = playback,
            )
            val here = screen.copy(
                id = "web",
                name = "Browser",
                kind = ConnectDevice.Kind.WEB,
                active = false,
                playback = null,
            )
            server.events.trySend(ConnectEvent.Devices(listOf(screen, here)))
            waitUntil(timeoutMillis = 10_000) { connect.devices.value.firstOrNull()?.playback == playback }
        }
        report(playback)
        waitUntil(timeoutMillis = 10_000) { connect.devices.value.size == 2 && connect.online.value }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(SCALE.toFloat()), LocalTvMode provides tv) {
                QuayTheme {
                    ProvideArtwork(store) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                            ConnectOverlay(host, store, wide = true, onOpenTitle = {})
                        }
                    }
                }
            }
        }
        checks(Shown(host, ::report))
        connect.stop()
    }

    private fun syncTitle() {
        runBlocking { seed(store) }
        sql("UPDATE titles SET backdrop = '/backdrop.jpg'")
    }

    private fun syncBlurhash() =
        sql("INSERT INTO image_placeholders (id, path, blurhash) VALUES ('b1', '/backdrop.jpg', '$BLURHASH')")

    /** Lets the bar's animations come to rest. */
    private fun ComposeUiTest.settle() = mainClock.advanceTimeBy(SETTLE_MS)

    /**
     * Runs the bar frame by frame until [condition], leaving the library and Coil real time on their own threads. It
     * gives up before the bar gives up on a cover, so an icon it waited for is there for its own reason.
     */
    private fun ComposeUiTest.await(what: String, condition: () -> Boolean) {
        repeat(AWAIT_FRAMES) {
            if (condition()) return settle()
            frame()
        }
        fail("$what never came")
    }

    private fun ComposeUiTest.frame() {
        Thread.sleep(AWAIT_FRAME_REAL_MS)
        mainClock.advanceTimeByFrame()
    }

    private fun ComposeUiTest.awaitRequest() = await("the picture's request") { requests.get() > 0 }

    private fun ComposeUiTest.awaitIcon() = await("the icon") { iconContrast() >= ICON }

    private fun ComposeUiTest.awaitPicture() {
        await("the picture") { showsPicture() }
        assertTrue(showsPicture(), "the picture went again")
    }

    private fun ComposeUiTest.showsPicture() = coverPixels().distinct().size > PICTURE_COLORS

    /** A cover may still come now, and no longer once the bar has waited [WAIT_SECONDS] for it. */
    private fun ComposeUiTest.assertGivesUp() {
        settle()
        assertPlace(icon = false)
        mainClock.advanceTimeBy(WAIT_SECONDS * 1_000L)
        settle()
        assertPlace(icon = true)
    }

    /**
     * The place reads as a picture's: its tile stands out from both the played part of the bar's fill, behind it, and
     * the part to come; with an [icon], that stands out from the tile. The title starts where it does beside a cover.
     */
    private fun ComposeUiTest.assertPlace(icon: Boolean) {
        val tile = coverTile()
        val pixels = onNodeWithTag(BAR_TAG).captureToImage().toPixelMap()
        val y = pixels.height - 3 * SCALE
        val fills = listOf(0.15f, 0.7f).map { pixels[(pixels.width * it).toInt(), y] }
        assertNotEquals(fills[0], fills[1], "the bar shows no progress")
        for (fill in fills) {
            assertTrue(contrastOf(tile, fill) >= TILE, "tile $tile on $fill: ${contrastOf(tile, fill)}")
        }
        if (icon) {
            assertTrue(iconContrast() >= ICON, "icon on its tile: ${iconContrast()}")
        } else {
            assertTrue(iconContrast() < ICON, "an icon while the cover may still come: ${iconContrast()}")
        }
        val title = onNodeWithText("Test Show", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(coverBounds().right + 12 * SCALE, title.left, 1f, "the title moved")
    }

    private fun ComposeUiTest.assertShimmers() {
        val frames = List(SWEEP_STEPS) {
            mainClock.advanceTimeBy(SWEEP_MS / SWEEP_STEPS)
            if (it == SWEEP_STEPS / 2) capture("cover-shimmer")
            coverPixels()
        }
        assertTrue(frames.distinct().size > SWEEP_STEPS / 2, "the tile doesn't shimmer")
    }

    private fun ComposeUiTest.coverBounds(): Rect {
        val bar = onNodeWithTag(BAR_TAG).fetchSemanticsNode().boundsInRoot
        val sizes = BarSizes.Wide
        val left = bar.left + sizes.inset.value * SCALE
        val top = bar.top + sizes.inset.value * SCALE
        val height = sizes.cover.value * SCALE
        return Rect(left, top, left + height * 16 / 9, top + height)
    }

    /** The cover's place, without its rounded corners' edges. */
    private fun ComposeUiTest.coverPixels(inset: Int = 4): List<Color> {
        val bar = onNodeWithTag(BAR_TAG).fetchSemanticsNode().boundsInRoot
        val bounds = coverBounds().translate(-bar.left, -bar.top).deflate(inset.toFloat() * SCALE)
        val pixels: PixelMap = onNodeWithTag(BAR_TAG).captureToImage().toPixelMap()
        return buildList {
            for (x in bounds.left.toInt() until bounds.right.toInt()) {
                for (y in bounds.top.toInt() until bounds.bottom.toInt()) add(pixels[x, y])
            }
        }
    }

    private fun ComposeUiTest.coverTile(): Color = coverPixels().groupingBy { it }.eachCount().maxBy { it.value }.key

    private fun ComposeUiTest.iconContrast(): Double {
        val tile = coverTile()
        return coverPixels().maxOf { contrastOf(it, tile) }
    }

    private fun ComposeUiTest.capture(name: String) {
        val image = onNodeWithTag(BAR_TAG).captureToImage()
        val png = Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(out, "$name.png").writeBytes(requireNotNull(png).bytes)
    }

    private companion object {
        const val WIDTH = 460
        const val SCALE = 2

        /** How far the tile stands out from the bar's fills, and WCAG's 3:1 for an icon. */
        const val TILE = 1.35
        const val ICON = 3.0

        /** More colours than any tile with an icon on it has, its smooth edges included. */
        const val PICTURE_COLORS = 300

        /** How long the bar waits for a cover. */
        const val WAIT_SECONDS = 10
        const val SETTLE_MS = 800L
        const val OPEN_MS = 2_000L

        /** 6 seconds of the bar's time, in which a slow machine has at least 11 to answer. */
        const val AWAIT_FRAMES = 375
        const val AWAIT_FRAME_REAL_MS = 30L
        const val SWEEP_MS = 1_400L
        const val SWEEP_STEPS = 8
        const val BLURHASH = "LEHV6nWB2yk8pyo0adR*.7kCMdnj"

        /** A picture of many colours. */
        fun mosaic(): CoilImage {
            val bitmap = Bitmap()
            bitmap.allocN32Pixels(64 * 5, 36 * 5)
            for (x in 0 until 64) {
                for (y in 0 until 36) {
                    val color = (0xFF shl 24) or (x * 4 shl 16) or (y * 7 shl 8) or 0x80
                    bitmap.erase(color, IRect.makeXYWH(x * 5, y * 5, 5, 5))
                }
            }
            bitmap.setImmutable()
            return bitmap.asImage()
        }

        val QUIET_FILL = ConnectTint.neutral(Color.Black, Color.Black, Color.White).progress
    }
}
