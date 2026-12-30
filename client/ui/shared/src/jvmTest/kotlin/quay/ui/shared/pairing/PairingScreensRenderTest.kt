package quay.ui.shared.pairing

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.ui.resources.Res
import quay.ui.resources.pair_done
import quay.ui.theme.QuayTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

private val screenshots =
    File(System.getProperty("quay.screenshotDir") ?: "build/screenshots", "pairing").apply { mkdirs() }

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.save(name: String) {
    val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
    File(screenshots, "$name.png").writeBytes(requireNotNull(png).bytes)
}

private class WaitingTv(private val answer: PairingAnswer<PairingRequest>) : PairingApprovalApi {
    override suspend fun lookup(code: String) = answer

    override suspend fun approve(code: String): PairingAnswer<Unit> = PairingAnswer.Ok(Unit)

    override suspend fun deny(code: String): PairingAnswer<Unit> = PairingAnswer.Ok(Unit)
}

@OptIn(ExperimentalTestApi::class)
class PairingScreensRenderTest {
    @Test
    fun tvShowsTheCodeAndItsQrCode() = runDesktopComposeUiTest(width = 1920, height = 1080) {
        val opened = mutableListOf<String>()
        setContent {
            // The TV's 10-foot scale: a 1080p screen is 960 dp wide.
            CompositionLocalProvider(LocalDensity provides Density(2f)) {
                QuayTheme {
                    SharedTvSignInScreen(
                        state = TvPairingState(
                            code = "K7QX-M4PD",
                            verificationUrl = "https://quay.example.org/pair?code=K7QX-M4PD",
                        ),
                        error = null,
                        onSignInHere = {},
                        onOpenPairPage = { opened += it },
                    )
                }
            }
        }
        onNodeWithText("K7QX-M4PD").assertIsDisplayed()
        onNodeWithText("On your phone or computer, scan the QR code or go to quay.example.org/pair").assertIsDisplayed()
        onNodeWithContentDescription("QR code that opens the sign-in page for this TV").assertIsDisplayed()
        onNodeWithText("Use the sign-in page here").assertIsDisplayed()
        save("tv-sign-in")
        onNodeWithText("Sign in on this TV").performClick()
        assertEquals(listOf("https://quay.example.org/pair?code=K7QX-M4PD"), opened)
    }

    @Test
    fun withoutASeparateBrowserTheTvOffersNoPairPage() = runDesktopComposeUiTest(width = 1920, height = 1080) {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f)) {
                QuayTheme {
                    SharedTvSignInScreen(
                        state = TvPairingState(
                            code = "K7QX-M4PD",
                            verificationUrl = "https://quay.example.org/pair?code=K7QX-M4PD",
                        ),
                        error = null,
                        onSignInHere = {},
                    )
                }
            }
        }
        onNodeWithText("Use the sign-in page here").assertIsDisplayed()
        onNodeWithText("Sign in on this TV").assertDoesNotExist()
    }

    @Test
    fun aSamsungTvSignsInOnlyOutsideTheApp() = runDesktopComposeUiTest(width = 1920, height = 1080) {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f)) {
                QuayTheme {
                    SharedTvSignInScreen(
                        state = TvPairingState(
                            code = "K7QX-M4PD",
                            verificationUrl = "https://quay.example.org/pair?code=K7QX-M4PD",
                        ),
                        error = null,
                        onOpenPairPage = {},
                    )
                }
            }
        }
        onNodeWithText("Sign in on this TV").assertIsDisplayed()
        onNodeWithText("Use the sign-in page here").assertDoesNotExist()
        save("tv-sign-in-samsung")
    }

    @Test
    fun accountAsksBeforeSigningATvIn() = runDesktopComposeUiTest(width = 480, height = 520) {
        val approval =
            PairingApproval(WaitingTv(PairingAnswer.Ok(PairingRequest("K7QX-M4PD", "Samsung TV"))), "k7qxm4pd")
        runBlocking { approval.lookUp() }
        setContent {
            QuayTheme {
                Surface {
                    Box(Modifier.width(440.dp).padding(20.dp)) {
                        PairingApprovalContent(approval, "Alex", onFinish = {}, finishLabel = Res.string.pair_done)
                    }
                }
            }
        }
        onNodeWithText("Samsung TV").assertIsDisplayed()
        onNodeWithText("Sign in").assertIsDisplayed()
        save("approve-tv")
    }

    @Test
    fun qrCodeAlone() = runDesktopComposeUiTest(width = 400, height = 400) {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                QrCodeImage("https://quay.example.org/pair?code=K7QX-M4PD", "QR", Modifier.size(400.dp))
            }
        }
        save("qr")
    }
}
