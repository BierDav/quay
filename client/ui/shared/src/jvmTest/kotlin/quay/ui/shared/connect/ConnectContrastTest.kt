package quay.ui.shared.connect

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.api.connect.ConnectEvent
import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectCastReceiver
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.ConnectPlayback
import quay.ui.theme.QuayPalette
import quay.ui.theme.QuayTheme
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Renders every Quay Connect surface in Quay's own theme and measures each text and icon against what is really
 * behind it: WCAG's 4.5:1 for text, 3:1 for icons. The screenshots and the measurements land in
 * `build/connect-contrast`.
 */
@OptIn(ExperimentalTestApi::class)
class ConnectContrastTest {
    private val out = File("build/connect-contrast").apply { mkdirs() }
    private val measured = mutableListOf<Measurement>()
    private val t0 = Instant.parse("2026-12-15T20:00:00Z")

    private val arrival = ConnectPlayback(
        durationSeconds = 6960.0,
        paused = true,
        positionSeconds = 1740.0,
        title = "Arrival",
        subtitle = "S1 E2 · Pilot",
        titleId = "0195a000-0000-7000-8000-000000000001",
        videoId = "0195a000-0000-7000-8000-000000000002",
    )

    private fun device(id: String, name: String, kind: ConnectDevice.Kind, playback: ConnectPlayback? = null) =
        ConnectDevice(
            active = playback != null,
            canPlay = true,
            connectedAt = t0,
            id = id,
            kind = kind,
            name = name,
            updatedAt = t0,
            playback = playback,
        )

    @Test
    fun `every Connect surface reads well in Quay's theme`() {
        // Phone: the bar, plain and tinted by a bright and a dark cover, then open into its devices.
        for ((name, cover) in listOf("phone-bar" to null, "phone-bar-bright" to BRIGHT, "phone-bar-dark" to DARK)) {
            render(name, 420, 860, wide = false, playing = true, cover = cover) { bar(name) }
        }
        for ((name, cover) in listOf("phone-open-bright" to BRIGHT, "phone-open-dark" to DARK)) {
            render(name, 420, 860, wide = false, playing = true, open = true, cover = cover) { open(name) }
        }
        // The open bar's first page: the volume, and the device it plays on as the row to the devices.
        for ((name, cover) in listOf("phone-main-bright" to BRIGHT, "phone-main-dark" to DARK)) {
            render(name, 420, 860, wide = false, playing = true, open = true, page = BarPage.MAIN, cover = cover) {
                bar(name)
                text(name, "Watch on")
                text(name, "Living room", nth = 1)
            }
        }
        // The open bar with its cast section below the Quay devices: its header, each receiver and the one it casts to.
        for ((name, cover) in listOf("phone-open-cast-bright" to BRIGHT, "phone-open-cast-dark" to DARK)) {
            render(name, 420, 860, wide = false, playing = true, open = true, cover = cover, cast = CAST) {
                open(name)
                castSection(name)
            }
        }
        render("wide-open-cast-idle", 1100, 800, wide = true, playing = false, open = true, cast = CAST) {
            castSection("wide-open-cast-idle")
        }
        // Wide windows (web, desktop): the bar, tinted both ways, hovered and open.
        render("wide-bar-bright", 1100, 800, wide = true, playing = true, cover = BRIGHT) { bar("wide-bar-bright") }
        render("wide-bar-dark", 1100, 800, wide = true, playing = true, cover = DARK) { bar("wide-bar-dark") }
        render("wide-bar-hovered", 1100, 800, wide = true, playing = true, cover = BRIGHT, hover = BAR_TAG) {
            bar("wide-bar-hovered")
        }
        render("wide-open-bright", 1100, 800, wide = true, playing = true, open = true, cover = BRIGHT) {
            open("wide-open-bright")
        }
        // Nothing playing: the bar as the device select, on a phone and a wide window, hovered and open.
        render("phone-idle", 420, 860, wide = false, playing = false, remembered = "tv") { idle("phone-idle") }
        render("wide-idle", 1100, 800, wide = true, playing = false) { idle("wide-idle", device = "This device") }
        render("wide-idle-hovered", 1100, 800, wide = true, playing = false, hover = BAR_TAG) {
            idle("wide-idle-hovered", device = "This device")
        }
        render("phone-idle-open", 420, 860, wide = false, playing = false, open = true, remembered = "tv") {
            idle("phone-idle-open")
            text("phone-idle-open", "Living room", nth = 1)
            text("phone-idle-open", "Ready to play")
            menuIcons("phone-idle-open", "Living room", active = true)
            text("phone-idle-open", "Pixel")
            text("phone-idle-open", "This device")
            menuIcons("phone-idle-open", "Pixel", active = false)
        }
        // The players' Play on card: playerInk on a tinted blur of the video, worst over a white frame.
        for ((name, frame) in listOf(
            "player-panel-dark-frame" to Color.Black,
            "player-panel-white-frame" to Color.White,
        )) {
            renderPanel(name, frame) {
                text(name, "Play on")
                text(name, "Living room")
                text(name, "Arrival · S1 E2 · Pilot · Paused")
                menuIcons(name, "Living room", active = true)
                text(name, "Pixel")
                text(name, "This device")
                menuIcons(name, "Pixel", active = false)
                text(name, "Cast to")
                text(name, "Kitchen TV")
                text(name, "Google Cast")
                text(name, "Bedroom speaker")
                text(name, "Casting from this device")
                menuIcons(name, "Bedroom speaker", active = true)
                text(name, "Den Apple TV")
                text(name, "AirPlay")
                menuIcons(name, "Den Apple TV", active = false)
            }
        }

        val report = buildString {
            appendLine("| surface | element | foreground | background | ratio | needs |")
            appendLine("|---|---|---|---|---|---|")
            for (m in measured) {
                appendLine(
                    "| ${m.surface} | ${m.element} | ${m.fg.hex()} | ${m.bg.hex()} | ${"%.2f".format(
                        m.ratio,
                    )} | ${m.needs} |",
                )
            }
        }
        File(out, "report.md").writeText(report)
        println(report)
        val failing = measured.filter { it.ratio < it.needs }
        assertTrue(failing.isEmpty(), "below WCAG:\n" + failing.joinToString("\n"))
    }

    /**
     * The bar: its title, the episode beside it, the device line and play/pause, each against both of the bar's
     * fills, the played part on the left and the part still to come.
     */
    private fun ComposeUiTest.bar(surface: String) {
        val bar = onNodeWithTag(BAR_TAG).fetchSemanticsNode().boundsInRoot
        val y = (bar.bottom - 3 * SCALE).toInt()
        val played = pixels[(bar.left + bar.width * 0.12f).toInt(), y]
        val toCome = pixels[(bar.left + bar.width * 0.7f).toInt(), y]
        check(played != toCome) { "$surface: the bar shows no progress fill" }
        for (fill in listOf(played, toCome)) {
            barElement(surface, "text \"Arrival\"", textBounds("Arrival"), fill, TEXT)
            barElement(surface, "text \"S1 E2 · Pilot\"", textBounds("S1 E2 · Pilot"), fill, TEXT)
            barElement(surface, "text \"Living room\"", textBounds("Living room"), fill, TEXT)
            measured += Measurement(surface, "play button on ${fill.hex()}", playContainer(), fill, ICON)
        }
        measure(surface, "icon \"Play\" on its button", iconBounds("Play"), ICON)
        onAllNodesWithContentDescription("Quay Connect", useUnmergedTree = true).fetchSemanticsNodes().let {
            check(it.isEmpty()) { "$surface: the bar still has a Connect button" }
        }
    }

    /** The play button's own colour: the most common pixel of its middle ring, around the glyph. */
    private fun ComposeUiTest.playContainer(): Color {
        val bounds = onAllNodesWithContentDescription("Play").fetchSemanticsNodes().first().boundsInRoot
        val ring = Rect(
            bounds.left + 4f * SCALE,
            bounds.center.y - 2f * SCALE,
            bounds.left + 10f * SCALE,
            bounds.center.y + 2f * SCALE,
        )
        return background(ring)
    }

    /** The idle bar: Quay's own fill with no progress, "Watch on" and the [device] to watch on. */
    private fun ComposeUiTest.idle(surface: String, device: String = "Living room") {
        val bar = onNodeWithTag(BAR_TAG).fetchSemanticsNode().boundsInRoot
        val y = (bar.bottom - 3 * SCALE).toInt()
        check(pixels[(bar.left + bar.width * 0.12f).toInt(), y] == pixels[(bar.left + bar.width * 0.7f).toInt(), y]) {
            "$surface: the idle bar shows a progress fill"
        }
        check(onAllNodesWithContentDescription("Play").fetchSemanticsNodes().isEmpty()) { "$surface: a play button" }
        text(surface, "Watch on")
        text(surface, device)
    }

    /**
     * The leading device icon of the menu item that names [name] and, when [active], its trailing check. In the open
     * bar the header names the playing device too; the item is the one below it.
     */
    private fun ComposeUiTest.menuIcons(surface: String, name: String, active: Boolean) {
        val header = onAllNodesWithTag(BAR_TAG).fetchSemanticsNodes().firstOrNull()?.boundsInRoot
        val row = onAllNodesWithText(name).fetchSemanticsNodes().map { it.boundsInRoot }
            .first { header == null || it.top >= header.bottom }
        val side = 44f * SCALE
        measure(surface, "icon of \"$name\"", Rect(row.left, row.top, row.left + side, row.bottom), ICON)
        if (active) measure(surface, "check of \"$name\"", Rect(row.right - side, row.top, row.right, row.bottom), ICON)
    }

    private fun ComposeUiTest.textBounds(text: String) =
        onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().first().boundsInRoot

    private fun ComposeUiTest.iconBounds(description: String): Rect {
        val bounds = onAllNodesWithContentDescription(description, useUnmergedTree = true).fetchSemanticsNodes()
            .first().boundsInRoot
        return bounds.deflate((bounds.width - 24f * SCALE).coerceAtLeast(0f) / 2)
    }

    /** The glyph in [bounds] against [fill], one of the bar's two fills (whichever it sits on now). */
    private fun barElement(surface: String, element: String, bounds: Rect, fill: Color, needs: Double) {
        val glyph = strongest(bounds, background(bounds))
        measured += Measurement(surface, "$element on ${fill.hex()}", glyph, fill, needs)
    }

    /**
     * The open bar: its header as the closed bar, the hint over the cover that opens the show, and every device in the
     * list below on the bar's own fill.
     */
    private fun ComposeUiTest.open(surface: String) {
        bar(surface)
        measure(
            surface,
            "open-show hint",
            onNodeWithTag(HINT_TAG, useUnmergedTree = true).fetchSemanticsNode()
                .boundsInRoot.let { it.deflate((it.height - 24f * SCALE).coerceAtLeast(0f) / 2) },
            ICON,
        )
        text(surface, "Living room", nth = 1)
        text(surface, "Arrival · S1 E2 · Pilot · Paused")
        menuIcons(surface, "Living room", active = true)
        text(surface, "Pixel")
        text(surface, "This device")
        menuIcons(surface, "Pixel", active = false)
    }

    /** The cast section: its header, then each receiver's name, line and icon, and the check of the one it casts to. */
    private fun ComposeUiTest.castSection(surface: String) {
        text(surface, "Cast to")
        text(surface, "Kitchen TV")
        text(surface, "Google Cast")
        menuIcons(surface, "Kitchen TV", active = false)
        text(surface, "Bedroom speaker")
        text(surface, "Casting from this device")
        menuIcons(surface, "Bedroom speaker", active = true)
    }

    private fun render(
        name: String,
        width: Int,
        height: Int,
        wide: Boolean,
        playing: Boolean,
        open: Boolean = false,
        page: BarPage = BarPage.DEVICES,
        cover: ByteArray? = null,
        hover: String? = null,
        remembered: String? = null,
        cast: ConnectCastTargets? = null,
        checks: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width * SCALE, height * SCALE, testTimeout = 3.minutes) {
        val server = FakeConnectServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val connect = QuayConnect(
            ConnectIdentity("phone", "Pixel", ConnectDevice.Kind.PHONE),
            server,
            scope,
            store = InMemoryConnectDeviceStore(remembered),
        )
        val host = ConnectHost(connect)
        connect.start()
        server.events.trySend(ConnectEvent.Online)
        server.events.trySend(
            ConnectEvent.Devices(
                listOf(
                    device("tv", "Living room", ConnectDevice.Kind.TV, arrival.takeIf { playing }),
                    device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                ),
            ),
        )
        setContent {
            Scaled {
                // The app's content behind the overlay.
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    ConnectOverlay(
                        host,
                        store = null,
                        wide = wide,
                        barBottom = 80.dp,
                        cast = cast,
                        onOpenTitle = {},
                        cover = { cover },
                    )
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { connect.devices.value.size == 2 }
        if (open) {
            host.expand()
            // The devices, behind the first page's row while something plays.
            host.page = page
            val shows = if (page == BarPage.MAIN && playing) MAIN_PAGE_TAG else PICK_LIST_TAG
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithTag(shows).fetchSemanticsNodes().isNotEmpty()
            }
        }
        waitForIdle()
        if (cover != null) awaitTint()
        hover?.let { onNodeWithTag(it).performMouseInput { moveTo(center) } }
        waitForIdle()
        capture(name)
        checks()
        scope.cancel()
    }

    private fun renderPanel(name: String, frame: Color, checks: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(420 * SCALE, 640 * SCALE, testTimeout = 3.minutes) {
            val server = FakeConnectServer()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val connect = QuayConnect(ConnectIdentity("phone", "Pixel", ConnectDevice.Kind.PHONE), server, scope)
            connect.start()
            server.events.trySend(ConnectEvent.Online)
            server.events.trySend(
                ConnectEvent.Devices(
                    listOf(
                        device("tv", "Living room", ConnectDevice.Kind.TV, arrival.copy(volume = 0.6))
                            .copy(receivers = listOf(DEN)),
                        device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                    ),
                ),
            )
            setContent {
                Scaled {
                    // As PlayerPanelSurface draws it: 0xCC282828 over the (blurred) video frame.
                    Box(Modifier.fillMaxSize().background(frame)) {
                        CompositionLocalProvider(LocalContentColor provides PLAYER_INK) {
                            Column(
                                Modifier.width(380.dp).fillMaxSize().background(Color(0xCC282828))
                                    .padding(start = 24.dp, end = 20.dp, top = 24.dp),
                            ) {
                                Text("Play on", style = MaterialTheme.typography.titleLarge)
                                ConnectPlayerList(connect, CAST, close = {}, ink = PLAYER_INK)
                            }
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { connect.devices.value.size == 2 }
            // What only the TV reaches, unfolded under its row.
            onNode(hasTestTag(throughArrowTag("tv"))).performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Den Apple TV").fetchSemanticsNodes().isNotEmpty() }
            // The pointer leaves, so no row shows hovered.
            onRoot().performMouseInput { moveTo(Offset(1f, 1f)) }
            waitForIdle()
            capture(name)
            checks()
            scope.cancel()
        }

    @Composable
    private fun Scaled(content: @Composable () -> Unit) {
        QuayTheme {
            CompositionLocalProvider(LocalDensity provides Density(SCALE.toFloat()), content = content)
        }
    }

    private lateinit var pixels: PixelMap

    /** Waits for the cover to load (off the test's clock) and the fill to settle into its tint. */
    private fun ComposeUiTest.awaitTint() {
        // A spot of plain fill: the bar's right end under the text.
        val bar = onNodeWithTag(BAR_TAG).fetchSemanticsNode().boundsInRoot
        val (x, y) = (bar.left + bar.width * 0.7f).toInt() to (bar.bottom - 3 * SCALE).toInt()
        // Quay's own fill, before the tint arrives.
        val neutral = QuayPalette.SurfaceContainerHighest
        waitUntil(timeoutMillis = 15_000) {
            mainClock.advanceTimeBy(100)
            onRoot().captureToImage().toPixelMap()[x, y] != neutral
        }
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
    }

    private fun ComposeUiTest.capture(name: String) {
        val image = onRoot().captureToImage()
        pixels = image.toPixelMap()
        val png = Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(out, "$name.png").writeBytes(requireNotNull(png).bytes)
    }

    private fun ComposeUiTest.text(surface: String, text: String, substring: Boolean = false, nth: Int = 0) {
        val nodes = onAllNodesWithText(text, substring = substring, useUnmergedTree = true).fetchSemanticsNodes()
        check(nodes.size > nth) { "$surface: no text \"$text\"" }
        measure(surface, "text \"$text\"", nodes[nth].boundsInRoot, TEXT)
    }

    private fun measure(surface: String, element: String, bounds: Rect, needs: Double) {
        val bg = background(bounds)
        measured += Measurement(surface, element, strongest(bounds, bg), bg, needs)
    }

    /** The colour most of [bounds] has: what the glyphs sit on. */
    private fun background(bounds: Rect): Color = pixelsIn(bounds).groupingBy { it }.eachCount().maxBy { it.value }.key

    /** The pixel in [bounds] that stands out most from [bg]: the glyph's solid colour. */
    private fun strongest(bounds: Rect, bg: Color): Color = pixelsIn(bounds).maxBy { contrast(it, bg) }

    private fun pixelsIn(bounds: Rect): List<Color> {
        val left = bounds.left.toInt().coerceIn(0, pixels.width - 1)
        val right = bounds.right.toInt().coerceIn(left + 1, pixels.width)
        val top = bounds.top.toInt().coerceIn(0, pixels.height - 1)
        val bottom = bounds.bottom.toInt().coerceIn(top + 1, pixels.height)
        return buildList { for (x in left until right) for (y in top until bottom) add(pixels[x, y]) }
    }

    private data class Measurement(
        val surface: String,
        val element: String,
        val fg: Color,
        val bg: Color,
        val needs: Double,
    ) {
        val ratio: Double get() = contrast(fg, bg)

        override fun toString() = "$surface $element: ${fg.hex()} on ${bg.hex()} = ${"%.2f".format(ratio)} < $needs"
    }

    private companion object {
        const val SCALE = 2
        const val TEXT = 4.5
        const val ICON = 3.0
        val PLAYER_INK = Color(0xFFF7F7F7)

        /** An Apple TV the living room TV reaches, which this device can cast to through it. */
        val DEN = ConnectCastReceiver(id = "den", kind = ConnectCastReceiver.Kind.AIRPLAY, name = "Den Apple TV")

        /** A Chromecast to pick and a speaker this device already casts to. */
        val CAST = object : ConnectCastTargets {
            private val targets = listOf(
                CastTarget("kitchen", "Kitchen TV", "Google Cast", Icons.Rounded.Cast),
                CastTarget(
                    "bedroom",
                    "Bedroom speaker",
                    "Casting from this device",
                    Icons.Rounded.CastConnected,
                    selected = true,
                ),
            )

            @Composable
            override fun targets(): List<CastTarget> = targets

            override fun pick(target: CastTarget) = Unit

            @Composable
            override fun casting() = true
        }

        /** A sunlit cover: pale sky, a yellow sun and orange sand. */
        val BRIGHT: ByteArray = cover(java.awt.Color(0xF4F1E6), java.awt.Color(0xFFD23F), java.awt.Color(0xF08A24))

        /** A night cover: near-black, deep navy and a teal glow. */
        val DARK: ByteArray = cover(java.awt.Color(0x05070C), java.awt.Color(0x0E1E4A), java.awt.Color(0x0F6B73))

        /** A 16:9 PNG: [sky] above, [sun] in it, [ground] below. */
        fun cover(sky: java.awt.Color, sun: java.awt.Color, ground: java.awt.Color): ByteArray {
            val image = BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            g.color = sky
            g.fillRect(0, 0, 320, 180)
            g.color = sun
            g.fillOval(200, 20, 70, 70)
            g.color = ground
            g.fillRect(0, 110, 320, 70)
            g.dispose()
            return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        }

        fun luminance(c: Color): Double {
            fun channel(v: Float): Double = if (v <= 0.04045f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
            return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
        }

        fun contrast(a: Color, b: Color): Double {
            val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
            return (hi + 0.05) / (lo + 0.05)
        }

        fun Color.hex(): String = "#%02X%02X%02X".format(
            (red * 255).toInt(),
            (green * 255).toInt(),
            (blue * 255).toInt(),
        )
    }
}
