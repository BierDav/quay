package quay.ui.shared.pairing

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Modules of light margin around a code, as the standard asks. */
private const val QUIET_ZONE = 4

/**
 * [text] as a QR code: dark modules on white whatever the theme, since phone cameras read dark-on-light best,
 * with its quiet zone, on a rounded card. Draws nothing when [text] is too long for a code.
 */
@Composable
fun QrCodeImage(text: String, contentDescription: String, modifier: Modifier = Modifier) {
    val code = remember(text) { QrCode.encode(text) } ?: return
    Canvas(
        modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White)
            .semantics { this.contentDescription = contentDescription },
    ) {
        val cells = code.size + QUIET_ZONE * 2
        val module = size.minDimension / cells
        // Slightly larger squares overlap their neighbours, so no hairline seams show between modules.
        val square = Size(module + 0.5f, module + 0.5f)
        for (y in 0 until code.size) {
            for (x in 0 until code.size) {
                if (code[x, y]) {
                    drawRect(Color.Black, Offset((x + QUIET_ZONE) * module, (y + QUIET_ZONE) * module), square)
                }
            }
        }
    }
}
