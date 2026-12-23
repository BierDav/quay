package quay.ui.shared

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.fetch.Fetcher
import coil3.request.Options
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import quay.ui.resources.Res
import quay.ui.resources.nav_account
import quay.ui.resources.nav_downloads
import quay.ui.resources.nav_home
import quay.ui.resources.nav_search
import quay.ui.shared.navigation.QuayRoute
import quay.ui.shared.navigation.TopLevelDestination
import quay.ui.shared.tv.LocalTvMode
import quay.ui.theme.QuayTheme
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import org.jetbrains.skia.Surface as SkiaSurface

/**
 * The side rail as every platform shows it: its layout in tall and short windows, pages bleeding under it, its
 * contrast over the brightest content, and display cutouts on either side. The bottom bar of phones held upright
 * shares its scrim and must keep the same contrast. Renders go to `build/screenshots`.
 */
@OptIn(ExperimentalTestApi::class)
class QuayRailTest {
    private val screenshots = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }

    @Test
    fun `account stays with the group until the gap below it is worth pinning`() {
        // 3 items of 60px and Account of 60px, 4px apart, need 160px between them before Account moves down.
        val tall = railLayout(height = 600, mainHeight = 188, accountHeight = 60, spacing = 4, minAccountGap = 160)
        assertTrue(tall.pinned)
        assertEquals(0, tall.mainTop)
        assertEquals(540, tall.accountTop)

        val short = railLayout(height = 400, mainHeight = 188, accountHeight = 60, spacing = 4, minAccountGap = 160)
        assertTrue(!short.pinned)
        assertEquals((400 - 252) / 2, short.mainTop)
        assertEquals(short.mainTop + 192, short.accountTop)
        // Centred: the same room above the group as below it.
        assertEquals(short.mainTop, 400 - (short.accountTop + 60))
    }

    @Test
    fun `a tall window pins Account to the bottom`() = renderRail("rail-tall", 1280, 800, page = Page.Busy) {
        val home = bounds("$ICON_TAG-Home")
        val account = bounds("Account")
        assertTrue(home.top < 40.dp, "Home starts at the top: $home")
        assertTrue(account.bottom > 800.dp - 40.dp, "Account sits at the bottom: $account")
    }

    @Test
    fun `a landscape phone centres every item as one group`() {
        // A Pixel in landscape: 412dp tall with the status bar on top and the gesture bar below.
        val insets = WindowInsets(top = 24.dp, bottom = 16.dp)
        renderRail("rail-short", 915, 412, page = Page.Busy, insets = insets) {
            val home = bounds("$ICON_TAG-Home")
            val account = bounds("Account")
            val above = home.top - 24.dp
            val below = 412.dp - 16.dp - account.bottom
            assertTrue(account.top - bounds("Downloads").bottom < 100.dp, "Account stays with the group")
            assertTrue(abs((above - below).value) < 12f, "group centred between the bars: $above above, $below below")
        }
    }

    @Test
    fun `pages bleed under the rail and start their content beside it`() {
        renderRail("rail-bleed-row", 1280, 800, page = Page.White, rowScroll = 0) {
            val firstCard = bounds(CARD_TAG)
            assertEquals(QuayRail.Width + 20.dp, firstCard.left, "the first card starts clear of the rail")
            assertPageUnderScrim(pixelAt(4.dp, 300.dp))
            // One gradient from the window's edge: darkest there, lighter under the labels, and only a trace left
            // where a page puts its start-edge controls (a title's back button, 16dp past the rail).
            val edge = pixelAt(1.dp, 300.dp).luminance()
            val labels = pixelAt(QuayRail.Width - 16.dp, 300.dp).luminance()
            val railEnd = pixelAt(QuayRail.Width, 300.dp).luminance()
            val gutter = pixelAt(QuayRail.Width + 16.dp, 300.dp).luminance()
            println("scrim over white: edge $edge, labels $labels, rail's end $railEnd, gutter $gutter")
            assertTrue(edge < labels && labels < railEnd && railEnd < gutter, "the scrim eases out all the way")
            assertTrue(gutter > 0.5f, "only a trace of scrim over the page's gutter: $gutter")
            // Past its reach the white page shows untouched.
            assertEquals(Color.White, pixelAt(QuayRail.Width + QuayRail.ScrimReach + 1.dp, 300.dp), "no scrim")
        }
        renderRail("rail-bleed-row-scrolled", 1280, 800, page = Page.Busy, rowScroll = 260) {
            assertTrue(bounds(CARD_TAG).left < QuayRail.Width, "a scrolled row runs under the rail")
        }
    }

    @Test
    fun `a TV's tint-only scrim follows the blurred scrim's gradient`() {
        val at = listOf(1.dp, 24.dp, 48.dp, 76.dp, QuayRail.Width, QuayRail.Width + 16.dp)
        val blurred = mutableListOf<Float>()
        val tinted = mutableListOf<Float>()
        renderRail("rail-scrim-white", 1280, 800, page = Page.White, withItems = false) {
            at.forEach { blurred += pixelAt(it, 300.dp).luminance() }
        }
        renderRail("rail-scrim-white-tv", 1280, 800, page = Page.White, withItems = false, tv = true) {
            at.forEach { tinted += pixelAt(it, 300.dp).luminance() }
        }
        println("scrim over white at $at: blurred $blurred, TV $tinted")
        for (i in at.indices) {
            assertTrue(abs(blurred[i] - tinted[i]) < 0.03f, "at ${at[i]}: blurred ${blurred[i]}, TV ${tinted[i]}")
        }
    }

    @Test
    fun `the scrim blurs only what lies under the rail or the bar, never the page's content beside them`() {
        // The same busy page with the live blur and with a TV's tint alone: wherever the two differ, the scrim blurred.
        fun blurredTo(bar: Boolean): Dp {
            val width = if (bar) 412 else 1280
            val height = if (bar) 915 else 800
            val shots = listOf(false, true).map { tv ->
                var pixels: PixelMap? = null
                renderRail(
                    "scrim-blur-${if (bar) "bar" else "rail"}-tv-$tv",
                    width,
                    height,
                    Page.Busy,
                    bar = bar,
                    withItems = false,
                    tv = tv,
                ) { pixels = onRoot().captureToImage().toPixelMap() }
                requireNotNull(pixels)
            }
            // Along a line across the scrim, from the window's edge inwards: the last pixel the blur changed. (Near the
            // edge the tint is too dark for the blur to show.)
            val steps = (if (bar) height else width) * SCALE
            val blurred = (0 until steps).filter { i ->
                val (x, y) = if (bar) (width / 2) * SCALE to (steps - 1 - i) else i to (height / 3) * SCALE
                val a = shots[0][x, y]
                val b = shots[1][x, y]
                abs(a.red - b.red) + abs(a.green - b.green) + abs(a.blue - b.blue) > 0.01f
            }
            return (blurred.last() / SCALE).dp
        }
        val rail = blurredTo(bar = false)
        println("the blur ends $rail from the rail's edge")
        assertTrue(rail > QuayRail.Width / 2, "the page under the rail is blurred, up to $rail")
        assertTrue(rail < QuayRail.Width, "no blur past the rail's end: $rail")
        val bar = blurredTo(bar = true)
        println("the blur ends $bar above the bar's bottom")
        assertTrue(bar > 40.dp, "the page under the bar is blurred, up to $bar above the bottom")
        assertTrue(bar < 80.dp, "no blur above the bar's top: $bar above the bottom")
    }

    @Test
    fun `icons and labels keep their contrast over white and busy bright pages`() =
        assertItemContrast("rail", 1280, 800, bar = false)

    @Test
    fun `the bottom bar keeps the rail's contrast over white and busy bright pages`() =
        assertItemContrast("bar", 412, 915, bar = true)

    @Test
    fun `pages bleed under the bottom bar and their content clears it`() {
        // A Pixel upright: the status bar on top, the gesture bar below.
        val insets = WindowInsets(top = 24.dp, bottom = 24.dp)
        renderRail("bar-bleed", 412, 915, page = Page.White, insets = insets, bar = true) {
            assertEquals(915.dp, bounds(PAGE_TAG).bottom, "the page runs to the window's bottom edge, under the bar")
            assertEquals(915.dp - 24.dp - 80.dp, bounds(CARD_TAG).bottom, "content ends above the bar")
            // The page draws under the bar, and the scrim covers it there.
            assertPageUnderScrim(pixelAt(206.dp, 915.dp - 4.dp))
            assertTrue(pixelAt(206.dp, 400.dp).luminance() > 0.95f, "the page shows above the bar")
        }
    }

    private fun assertItemContrast(shell: String, width: Int, height: Int, bar: Boolean) {
        val report = StringBuilder()
        for (page in listOf(Page.White, Page.Busy)) {
            val name = page.name.lowercase()
            var items = emptyMap<String, ItemBounds>()
            renderRail("$shell-contrast-$name", width, height, page = page, bar = bar) {
                items = listOf("Home", "Search", "Downloads", "Account").associateWith { label ->
                    ItemBounds(icon = bounds("$ICON_TAG-$label"), label = bounds(label))
                }
            }
            // The same window without items: what the items sit on is the scrimmed page alone.
            var behind: PixelMap? = null
            renderRail("$shell-contrast-$name-scrim", width, height, page = page, withItems = false, bar = bar) {
                behind = onRoot().captureToImage().toPixelMap()
            }
            val pixels = requireNotNull(behind)
            val colors = QuayDarkColors
            for ((label, item) in items) {
                val selected = label == "Home"
                val labelColor = if (selected) colors.primary else colors.onSurfaceVariant
                val labelContrast = worstContrast(labelColor, pixels, item.label)
                val iconContrast = if (selected) {
                    contrast(colors.onPrimary, colors.primary) // on the opaque indicator pill
                } else {
                    worstContrast(colors.onSurfaceVariant, pixels, item.icon)
                }
                report.appendLine(
                    "$name $label: icon ${"%.2f".format(iconContrast)}:1, label ${"%.2f".format(labelContrast)}:1",
                )
                assertTrue(iconContrast >= 3.0, "$name $label icon contrast $iconContrast")
                assertTrue(labelContrast >= 4.5, "$name $label label contrast $labelContrast")
                if (selected) {
                    // The pill itself against what is around it (WCAG 1.4.11, non-text contrast).
                    val icon = item.icon
                    val center = DpRect(
                        (icon.left + icon.right) / 2 - 32.dp,
                        (icon.top + icon.bottom) / 2 - 16.dp,
                        (icon.left + icon.right) / 2 + 32.dp,
                        (icon.top + icon.bottom) / 2 + 16.dp,
                    )
                    val pill = worstContrast(colors.primary, pixels, center)
                    report.appendLine("$name $label: indicator pill ${"%.2f".format(pill)}:1")
                    assertTrue(pill >= 3.0, "$name indicator pill contrast $pill")
                }
            }
        }
        File(screenshots, "$shell-contrast.txt").writeText(report.toString())
        println(report)
    }

    @Test
    fun `a cutout on the rail's side moves the items, not the page`() {
        // A hole-punch camera on the left in landscape: the cutout and the status bar.
        val insets = WindowInsets(left = 44.dp, top = 24.dp, bottom = 16.dp)
        renderRail("rail-cutout-left", 915, 412, page = Page.White, insets = insets) {
            assertTrue(bounds("$ICON_TAG-Home").left > 44.dp, "items sit past the cutout")
            assertEquals(44.dp + QuayRail.Width + 20.dp, bounds(CARD_TAG).left, "content starts past cutout and rail")
            // The page runs under the cutout to the physical edge, and the scrim covers it there.
            assertPageUnderScrim(pixelAt(2.dp, 200.dp))
            // Past the scrim the white page shows: it filled the window from its edge.
            assertTrue(pixelAt(400.dp, 60.dp).luminance() > 0.95f, "the page shows beside the rail")
        }
    }

    @Test
    fun `a cutout on the other side leaves the rail at the edge and pads only the content`() {
        val insets = WindowInsets(right = 44.dp, top = 24.dp, bottom = 16.dp)
        renderRail("rail-cutout-right", 915, 412, page = Page.White, insets = insets) {
            val home = bounds("$ICON_TAG-Home")
            assertTrue(home.left < QuayRail.Width / 2, "the rail stays at the left edge: $home")
            assertEquals(QuayRail.Width + 20.dp, bounds(CARD_TAG).left)
            assertEquals(44.dp, bounds(PAGE_TAG).right - bounds(CONTENT_END_TAG).right, "content clears the cutout")
        }
    }

    @Test
    fun `the keyboard pushes only page content, never the rail or the bottom bar off the navigation bar`() {
        // A gesture bar 48dp tall, and a keyboard far taller: it must not cancel the bar's inset out.
        val insets = WindowInsets(bottom = 48.dp)
        val keyboard = WindowInsets(bottom = 300.dp)
        for (wide in listOf(true, false)) {
            val width = if (wide) 1280 else 412
            val height = 860
            var pageBottom = (-1).dp
            runDesktopComposeUiTest(width, height, testTimeout = 2.minutes) {
                setContent {
                    QuayTheme {
                        Surface {
                            val chrome = ShellChrome(windowInsets = insets, imeInsets = keyboard)
                            val page: @Composable () -> Unit = {
                                pageBottom = pagePadding().calculateBottomPadding()
                            }
                            if (wide) {
                                RailShell(testItems(), TopLevelDestination.HOME, {}, chrome, pages = page)
                            } else {
                                BarShell(testItems(), TopLevelDestination.HOME, {}, chrome, pages = page)
                            }
                        }
                    }
                }
                waitForIdle()
                val lowest = onNodeWithText("Account", useUnmergedTree = true).getUnclippedBoundsInRoot().bottom
                assertTrue(lowest <= height.dp - 48.dp, "wide=$wide: Account clears the navigation bar: $lowest")
                // The page runs under the bar too, so its content clears whichever rises higher: here the keyboard.
                assertEquals(300.dp, pageBottom, "wide=$wide: the page clears the keyboard")
            }
        }
    }

    @Test
    fun `the keyboard covers the Connect bar, so a page clears only the keyboard`() {
        val insets = WindowInsets(bottom = 48.dp)
        val connect = 88.dp
        for (wide in listOf(true, false)) {
            for (keyboard in listOf(0.dp, 300.dp)) {
                var pageBottom = (-1).dp
                runDesktopComposeUiTest(if (wide) 1280 else 412, 860, testTimeout = 2.minutes) {
                    setContent {
                        QuayTheme {
                            Surface {
                                val ime = WindowInsets(bottom = keyboard)
                                val chrome = ShellChrome(windowInsets = insets, imeInsets = ime)
                                val page: @Composable () -> Unit = {
                                    pageBottom = pagePadding().calculateBottomPadding()
                                }
                                val items = testItems()
                                val home = TopLevelDestination.HOME
                                if (wide) {
                                    RailShell(items, home, {}, chrome, bottomClearance = connect, pages = page)
                                } else {
                                    BarShell(items, home, {}, chrome, bottomClearance = connect, pages = page)
                                }
                            }
                        }
                    }
                    waitForIdle()
                }
                val bars = if (wide) 48.dp else 48.dp + 80.dp
                val expected = if (keyboard > 0.dp) keyboard else bars + connect
                assertEquals(expected, pageBottom, "wide=$wide, keyboard=$keyboard")
            }
        }
    }

    @Test
    fun `Account keeps the colour of the rail's other icons when the profile's photo can't be loaded`() {
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(PlatformContext.INSTANCE).components { add(MissingPhotos) }.build(),
        )
        val icons = try {
            listOf(null, "https://quay.test/photo.jpg").map { photo ->
                var pixels: PixelMap? = null
                val name = if (photo == null) "rail-account-no-photo" else "rail-account-missing-photo"
                renderRail(name, 1280, 800, Page.Busy, accountIcon = { AccountNavigationIcon(photo) }) {
                    pixels = onRoot().captureToImage().toPixelMap()
                }
                requireNotNull(pixels)
            }
        } finally {
            SingletonImageLoader.reset()
        }
        // Account's icon, 24dp wide above its label at the bottom of the rail.
        val left = (QuayRail.Width.value.toInt() / 2 - 12) * SCALE
        val (plain, replacement) = icons.map { pixels ->
            (730 * SCALE until 760 * SCALE).flatMap { y ->
                (left until left + 24 * SCALE).map { x -> pixels[x, y].luminance() }
            }
        }
        val icon = QuayDarkColors.onSurfaceVariant.luminance()
        assertEquals(icon, plain.max(), 0.02f, "the icon is where this looks")
        val worst = plain.zip(replacement).maxOf { (a, b) -> abs(a - b) }
        assertTrue(worst < 0.02f, "the replacement icon differs by $worst from the icon of a profile without a photo")
    }

    /** The white page shows through the scrim at [pixel]: lighter than the bare page, but darkened. */
    private fun assertPageUnderScrim(pixel: Color) {
        val page = QuayDarkColors.background
        assertTrue(pixel.red > page.red + 0.03f, "the page draws here: $pixel")
        assertTrue(pixel.luminance() < 0.05f, "the scrim covers it: $pixel")
    }

    private class ItemBounds(val icon: DpRect, val label: DpRect)

    private enum class Page { White, Busy }

    /**
     * Renders [RailShell], or [BarShell] when [bar], at 2x over a full-window [page] with a row of cards that uses
     * the page's gutters; as a TV shows it when [tv].
     */
    private fun renderRail(
        name: String,
        width: Int,
        height: Int,
        page: Page,
        insets: WindowInsets = WindowInsets(0.dp),
        withItems: Boolean = true,
        rowScroll: Int = 0,
        bar: Boolean = false,
        tv: Boolean = false,
        accountIcon: (@Composable () -> Unit)? = null,
        checks: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width * SCALE, height * SCALE, testTimeout = 2.minutes) {
        val image = if (page == Page.White) whiteImage() else busyImage()
        val row = LazyListState(firstVisibleItemScrollOffset = rowScroll * SCALE)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(SCALE.toFloat()), LocalTvMode provides tv) {
                QuayTheme {
                    Surface {
                        val items = if (withItems) testItems(accountIcon) else emptyList()
                        val chrome = ShellChrome(windowInsets = insets)
                        if (bar) {
                            BarShell(items, TopLevelDestination.HOME, {}, chrome) { TestPage(image, row) }
                        } else {
                            RailShell(items, TopLevelDestination.HOME, {}, chrome) { TestPage(image, row) }
                        }
                    }
                }
            }
        }
        waitForIdle()
        val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(screenshots, "$name.png").writeBytes(requireNotNull(png).bytes)
        checks()
    }

    private fun ComposeUiTest.bounds(textOrTag: String): DpRect {
        val node = if (textOrTag.startsWith("tag:")) {
            onNodeWithTag(textOrTag, useUnmergedTree = true)
        } else {
            onNodeWithText(textOrTag, useUnmergedTree = true)
        }
        return node.getUnclippedBoundsInRoot().let { DpRect(it.left, it.top, it.right, it.bottom) }
    }

    private fun ComposeUiTest.pixelAt(x: Dp, y: Dp): Color =
        onRoot().captureToImage().toPixelMap()[(x.value * SCALE).toInt(), (y.value * SCALE).toInt()]

    /** The lowest contrast [foreground] has against any pixel of [pixels] inside [area]. */
    private fun worstContrast(foreground: Color, pixels: PixelMap, area: DpRect): Double {
        val rect = Rect(area.left.value, area.top.value, area.right.value, area.bottom.value)
        var worst = Double.MAX_VALUE
        for (y in (rect.top * SCALE).toInt() until (rect.bottom * SCALE).toInt()) {
            for (x in (rect.left * SCALE).toInt() until (rect.right * SCALE).toInt()) {
                worst = min(worst, contrast(foreground, pixels[x, y]))
            }
        }
        return worst
    }
}

private const val SCALE = 2
private const val CARD_TAG = "tag:card"
private const val PAGE_TAG = "tag:page"
private const val CONTENT_END_TAG = "tag:content-end"
private const val ICON_TAG = "tag:icon"

private val QuayDarkColors = quay.ui.theme.QuayDarkColorScheme

/** WCAG 2 contrast ratio between two opaque colours. */
private fun contrast(a: Color, b: Color): Double {
    val la = a.luminance().toDouble()
    val lb = b.luminance().toDouble()
    return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
}

@Composable
private fun testItems(accountIcon: (@Composable () -> Unit)? = null): List<NavItem> = listOf(
    NavItem(TopLevelDestination.HOME, QuayRoute.Home, Res.string.nav_home) { TestIcon(Icons.Rounded.Home, "Home") },
    NavItem(TopLevelDestination.SEARCH, QuayRoute.Search, Res.string.nav_search) {
        TestIcon(Icons.Rounded.Search, "Search")
    },
    NavItem(TopLevelDestination.DOWNLOADS, QuayRoute.Downloads, Res.string.nav_downloads) {
        TestIcon(Icons.Rounded.Download, "Downloads")
    },
    NavItem(TopLevelDestination.ACCOUNT, QuayRoute.Account, Res.string.nav_account) {
        if (accountIcon != null) accountIcon() else TestIcon(Icons.Rounded.AccountCircle, "Account")
    },
)

/** A server that has none of the pictures asked for. */
private object MissingPhotos : Fetcher.Factory<Uri> {
    override fun create(data: Uri, options: Options, imageLoader: ImageLoader) =
        Fetcher { throw IOException("HTTP 404") }
}

@Composable
private fun TestIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String) =
    Icon(icon, contentDescription = null, modifier = Modifier.testTag("$ICON_TAG-$label"))

/** A page as Home lays one out: artwork to every edge, and a row whose first card starts beside the rail. */
@Composable
private fun TestPage(image: ImageBitmap, row: LazyListState) {
    Box(Modifier.fillMaxSize().testTag(PAGE_TAG)) {
        Image(image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxWidth().padding(pageSides()).align(Alignment.TopEnd)) {
            Box(Modifier.align(Alignment.TopEnd).width(1.dp).aspectRatio(1f).testTag(CONTENT_END_TAG))
        }
        LazyRow(
            state = row,
            modifier = Modifier.align(Alignment.BottomStart).padding(bottom = pagePadding().calculateBottomPadding()),
            contentPadding = gutters(20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(12) { index ->
                Box(
                    Modifier.width(180.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(16.dp))
                        .background(if (index % 2 == 0) Color(0xFFFFF4D6) else Color(0xFFD6F0FF))
                        .then(if (index == 0) Modifier.testTag(CARD_TAG) else Modifier),
                ) {
                    Text(
                        "Card ${index + 1}",
                        color = Color.Black,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }
    }
}

private fun whiteImage(): ImageBitmap = solidImage(0xFFFFFFFF.toInt())

private fun solidImage(argb: Int): ImageBitmap {
    val surface = SkiaSurface.makeRasterN32Premul(64, 64)
    surface.canvas.clear(argb)
    return surface.makeImageSnapshot().toComposeImageBitmap()
}

/** Bright, busy artwork: pale saturated tiles, white blocks and hard edges, the worst for a dark rail. */
private fun busyImage(width: Int = 1280, height: Int = 800): ImageBitmap {
    val surface = SkiaSurface.makeRasterN32Premul(width, height)
    val paint = Paint()
    val palette = intArrayOf(
        0xFFFFFFFF.toInt(),
        0xFFFFF176.toInt(),
        0xFF80DEEA.toInt(),
        0xFFF8BBD0.toInt(),
        0xFFC5E1A5.toInt(),
        0xFFFFCC80.toInt(),
        0xFFE1BEE7.toInt(),
    )
    for (y in 0 until height step 20) {
        for (x in 0 until width step 20) {
            paint.color = palette[((x / 20) * 7 + (y / 20) * 3 + (x xor y) / 40) % palette.size]
            surface.canvas.drawRect(org.jetbrains.skia.Rect.makeXYWH(x.toFloat(), y.toFloat(), 20f, 20f), paint)
        }
    }
    return surface.makeImageSnapshot().toComposeImageBitmap()
}

private fun Image.toComposeImageBitmap(): ImageBitmap {
    val bitmap = org.jetbrains.skia.Bitmap()
    bitmap.allocN32Pixels(width, height)
    readPixels(bitmap, 0, 0)
    bitmap.setImmutable()
    return bitmap.asComposeImageBitmap()
}
