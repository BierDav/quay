package quay.ui.shared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.materialkolor.hct.Hct
import quay.ui.resources.Res
import quay.ui.resources.nav_home
import quay.ui.resources.nav_search
import quay.ui.shared.connect.contrastOf
import quay.ui.shared.navigation.QuayRoute
import quay.ui.shared.navigation.TopLevelDestination
import quay.ui.theme.QuayDarkColorScheme
import quay.ui.theme.QuayTheme
import kotlin.math.abs
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TitleThemeTest {
    @Test
    fun `every seeded scheme keeps text readable on its container`() {
        for ((name, seed) in extremeSeeds) {
            val scheme = titleColorScheme(seed) ?: QuayDarkColorScheme
            for ((pair, text, container) in scheme.textPairs()) {
                val ratio = contrastOf(text, container)
                assertTrue(ratio >= 4.5, "$name: $pair is only %.2f:1".format(ratio))
            }
        }
    }

    @Test
    fun `a colourful seed leads the scheme while a grey one keeps Quay's neutral look`() {
        for ((name, seed) in extremeSeeds.filterKeys { it in setOf("saturated red", "deep blue", "acid yellow") }) {
            val primary = assertNotNull(titleColorScheme(seed), name).primary
            assertTrue(hueDistance(seed, primary) < 25.0, "$name: primary $primary keeps the seed's hue")
        }
        assertNull(titleColorScheme(Color.Gray), "grey artwork invents no hue")
        assertNull(titleColorScheme(Color(0xFFF7F7F5)), "near-white artwork invents no hue")
    }

    @Test
    fun `the bar eases to the top page's colours and back while the page keeps its own and never recomposes`() =
        runDesktopComposeUiTest(412, 400) {
            val red = assertNotNull(titleColorScheme(Color(0xFFD01010)))
            var top by mutableStateOf<ColorScheme?>(null)
            var pageCompositions = 0
            var pagePrimary = Color.Unspecified
            setContent {
                QuayTheme {
                    val nav = rememberEasedScheme { top ?: QuayDarkColorScheme }
                    BarShell(barItems, TopLevelDestination.HOME, {}, ShellChrome(WindowInsets(0)), nav) {
                        // Reads the theme, so it would recompose were the theme around it to change.
                        pagePrimary = MaterialTheme.colorScheme.primary
                        SideEffect { pageCompositions++ }
                        Box(Modifier.fillMaxSize())
                    }
                }
            }
            waitForIdle()
            assertClose(QuayDarkColorScheme.primary, indicator(), "the bar starts in Quay's scheme")
            val composed = pageCompositions

            mainClock.autoAdvance = false
            top = red
            mainClock.advanceTimeByFrame()
            mainClock.advanceTimeBy(FRAME_MS * 3)
            val midway = indicator()
            assertFar(QuayDarkColorScheme.primary, midway, "the bar's colours ease, not cut")
            assertFar(red.primary, midway, "the bar's colours ease, not cut")
            mainClock.advanceTimeBy(SETTLE_MS)
            assertClose(red.primary, indicator(), "the bar settles on the top page's primary")

            top = null
            mainClock.advanceTimeByFrame()
            mainClock.advanceTimeBy(FRAME_MS * 3)
            assertFar(QuayDarkColorScheme.primary, indicator(), "and eases back")
            mainClock.advanceTimeBy(SETTLE_MS)
            assertClose(QuayDarkColorScheme.primary, indicator(), "back in Quay's scheme")

            assertEquals(composed, pageCompositions, "the page never recomposes while the bar eases")
            assertEquals(QuayDarkColorScheme.primary, pagePrimary, "the page keeps its own colours")
        }

    @Test
    fun `a swipe holds the bar between two pages' colours and letting go eases on from there`() =
        runDesktopComposeUiTest {
            val red = assertNotNull(titleColorScheme(Color(0xFFD01010)))
            var top by mutableStateOf(red)
            lateinit var eased: EasedScheme
            setContent { QuayTheme { eased = rememberEasedScheme { top } } }
            waitForIdle()
            assertEquals(red.primary, eased.scheme.primary)

            mainClock.autoAdvance = false
            eased.follow(red, QuayDarkColorScheme, 0.5f)
            mainClock.advanceTimeByFrame()
            val held = eased.scheme.primary
            assertClose(lerp(red.primary, QuayDarkColorScheme.primary, 0.5f), held, "halfway between the two pages")

            // The swipe went through: the page below is on top, and the colours carry on from where they were.
            eased.release()
            top = QuayDarkColorScheme
            mainClock.advanceTimeByFrame()
            assertClose(held, eased.scheme.primary, "no jump as the fingers let go", tolerance = 0.06f)
            mainClock.advanceTimeBy(SETTLE_MS)
            assertEquals(QuayDarkColorScheme.primary, eased.scheme.primary)
        }

    /** The selected item's indicator, the bar's primary, beside its icon. */
    private fun ComposeUiTest.indicator(): Color {
        val icon = onNodeWithTag(NAV_ICON, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val pixels = onRoot().captureToImage().toPixelMap()
        return with(density) {
            pixels[(icon.right + 6.dp).roundToPx(), ((icon.top + icon.bottom) / 2).roundToPx()]
        }
    }

    private fun assertClose(expected: Color, actual: Color, message: String, tolerance: Float = 0.02f) =
        assertTrue(distance(expected, actual) <= tolerance, "$message: expected $expected, got $actual")

    private fun assertFar(other: Color, actual: Color, message: String) =
        assertTrue(distance(other, actual) > 0.04f, "$message: $actual is $other")

    private fun distance(a: Color, b: Color) = maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))

    private fun hueDistance(a: Color, b: Color): Double {
        val d = abs(Hct.fromInt(a.toArgb()).hue - Hct.fromInt(b.toArgb()).hue)
        return min(d, 360.0 - d)
    }

    private companion object {
        const val FRAME_MS = 16L
        const val NAV_ICON = "nav-icon"

        val barItems = listOf(
            NavItem(TopLevelDestination.HOME, QuayRoute.Home, Res.string.nav_home) {
                Icon(Icons.Rounded.Home, contentDescription = null, modifier = Modifier.testTag(NAV_ICON))
            },
            NavItem(TopLevelDestination.SEARCH, QuayRoute.Search, Res.string.nav_search) {
                Icon(Icons.Rounded.Search, contentDescription = null)
            },
        )
        const val SETTLE_MS = 2_000L

        val extremeSeeds = mapOf(
            "saturated red" to Color(0xFFFF0000),
            "deep blue" to Color(0xFF0A2AD0),
            "acid yellow" to Color(0xFFE8F000),
            "near-black" to Color(0xFF140808),
            "near-white" to Color(0xFFFFF8F0),
            "grey" to Color(0xFF808080),
        )

        /** Each text role and the container it is read on. */
        fun ColorScheme.textPairs() = listOf(
            Triple("onPrimary on primary", onPrimary, primary),
            Triple("onPrimaryContainer on primaryContainer", onPrimaryContainer, primaryContainer),
            Triple("onSecondary on secondary", onSecondary, secondary),
            Triple("onSecondaryContainer on secondaryContainer", onSecondaryContainer, secondaryContainer),
            Triple("onTertiary on tertiary", onTertiary, tertiary),
            Triple("onTertiaryContainer on tertiaryContainer", onTertiaryContainer, tertiaryContainer),
            Triple("onBackground on background", onBackground, background),
            Triple("onSurface on surface", onSurface, surface),
            Triple("onSurface on surfaceContainerHighest", onSurface, surfaceContainerHighest),
            Triple("onSurfaceVariant on surface", onSurfaceVariant, surface),
            Triple("onSurfaceVariant on surfaceContainerHigh", onSurfaceVariant, surfaceContainerHigh),
            Triple("primary on surface", primary, surface),
            Triple("inverseOnSurface on inverseSurface", inverseOnSurface, inverseSurface),
            Triple("onError on error", onError, error),
            Triple("onErrorContainer on errorContainer", onErrorContainer, errorContainer),
        )
    }
}
