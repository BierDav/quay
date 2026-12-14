package quay.ui.shared.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private const val FRESH_THRESHOLD = 60
private val TomatoRed = Color(0xFFFA320A)
private val TomatoHighlight = Color(0xFFFF6E4A)
private val LeafGreen = Color(0xFF0AC855)
private val SplatGreen = Color(0xFF39B54A)

/**
 * Displays a Rotten Tomatoes Tomatometer score in Google TV's style: a crisp red fresh tomato for scores
 * >= 60% or green splat below 60%, paired directly with the percentage.
 */
@Composable
internal fun RottenTomatoesBadge(
    score: Int,
    modifier: Modifier = Modifier,
    iconSize: Dp = 15.dp,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    textColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val fresh = score >= FRESH_THRESHOLD
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (fresh) {
            FreshTomatoIcon(Modifier.size(iconSize))
        } else {
            RottenSplatIcon(Modifier.size(iconSize))
        }
        Text(
            text = "$score%",
            style = textStyle.copy(fontWeight = FontWeight.Medium),
            color = textColor,
        )
    }
}

@Composable
private fun FreshTomatoIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        // Round plump tomato body
        drawCircle(
            color = TomatoRed,
            radius = w * 0.42f,
            center = Offset(w * 0.50f, h * 0.58f),
        )
        // Subtle specular highlight
        drawCircle(
            color = TomatoHighlight.copy(alpha = 0.55f),
            radius = w * 0.12f,
            center = Offset(w * 0.36f, h * 0.46f),
        )
        // Green calyx crown & stem
        val calyx = Path().apply {
            moveTo(w * 0.50f, h * 0.08f)
            lineTo(w * 0.56f, h * 0.24f)
            lineTo(w * 0.78f, h * 0.20f)
            lineTo(w * 0.62f, h * 0.33f)
            lineTo(w * 0.72f, h * 0.44f)
            lineTo(w * 0.50f, h * 0.34f)
            lineTo(w * 0.28f, h * 0.44f)
            lineTo(w * 0.38f, h * 0.33f)
            lineTo(w * 0.22f, h * 0.20f)
            lineTo(w * 0.44f, h * 0.24f)
            close()
        }
        drawPath(calyx, color = LeafGreen)
    }
}

@Composable
private fun RottenSplatIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val splat = Path().apply {
            moveTo(w * 0.50f, h * 0.06f)
            lineTo(w * 0.60f, h * 0.28f)
            lineTo(w * 0.86f, h * 0.16f)
            lineTo(w * 0.74f, h * 0.42f)
            lineTo(w * 0.96f, h * 0.56f)
            lineTo(w * 0.72f, h * 0.66f)
            lineTo(w * 0.80f, h * 0.90f)
            lineTo(w * 0.56f, h * 0.76f)
            lineTo(w * 0.44f, h * 0.96f)
            lineTo(w * 0.38f, h * 0.72f)
            lineTo(w * 0.12f, h * 0.80f)
            lineTo(w * 0.26f, h * 0.56f)
            lineTo(w * 0.06f, h * 0.40f)
            lineTo(w * 0.30f, h * 0.34f)
            lineTo(w * 0.24f, h * 0.12f)
            lineTo(w * 0.44f, h * 0.26f)
            close()
        }
        drawPath(splat, color = SplatGreen)
    }
}
