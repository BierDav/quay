package quay.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTrackpadInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class DesktopOverscrollTest {
    @Test
    fun `trackpad pulling from a resting edge stretches and then settles`() = runDesktopComposeUiTest(240, 240) {
        lateinit var endPan: () -> Unit
        setContent {
            DesktopOverscroll { stretch, trackpad ->
                endPan = trackpad::endPan
                Box(Modifier.fillMaxSize().background(Color.Black).then(stretch)) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        Spacer(Modifier.height(100.dp))
                        Box(Modifier.fillMaxWidth().height(10.dp).background(Color.Red))
                        Spacer(Modifier.height(500.dp))
                    }
                }
            }
        }
        fun marker() = onRoot().captureToImage().toPixelMap()[120, 101]
        assertEquals(Color.Red, marker())
        onRoot().performTrackpadInput {
            moveTo(center)
            panStart()
            panMoveBy(Offset(0f, -160f))
        }
        assertEquals(Color.Black, marker())
        onRoot().performTrackpadInput { panEnd() }
        waitForIdle()
        assertEquals(Color.Red, marker())

        onRoot().performTrackpadInput {
            panStart()
            panMoveBy(Offset(0f, -160f))
        }
        assertEquals(Color.Black, marker())
        // Native back captures the stream here, so no PanEnd reaches Compose.
        runOnIdle { endPan() }
        waitForIdle()
        assertEquals(Color.Red, marker())
    }
}
