@file:Suppress("MatchingDeclarationName") // Shared hero building blocks, not just the HeroScrim enum.

package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import quay.ui.shared.tmdbArtworkUrl

/** How a full-bleed title hero darkens its artwork so text on it stays readable. */
internal enum class HeroScrim {
    /** Copy sits on the left over the artwork (desktop, tablets). */
    WIDE,

    /** Copy sits below the artwork; only the bottom edge fades into the page. */
    NARROW,

    /** Copy is centered over the lower part of the artwork (phone home hero). */
    NARROW_OVERLAY,
}

/**
 * Draws the hero scrim over a [size]d artwork. The desktop rail redraws the same scrim over its mirrored copy
 * of the artwork, so both must come from here to blend seamlessly. The gradients are laid out over [size] alone;
 * [bleed] only paints their end colours further past every edge.
 */
internal fun DrawScope.drawHeroScrim(
    scrim: HeroScrim,
    background: Color,
    bleed: Float = 0f,
    blendMode: BlendMode = DrawScope.DefaultBlendMode,
) {
    val vertical = when (scrim) {
        HeroScrim.NARROW_OVERLAY -> Brush.verticalGradient(
            0f to Color.Black.copy(alpha = 0.24f),
            0.25f to Color.Transparent,
            0.45f to background.copy(alpha = 0.22f),
            0.72f to background.copy(alpha = 0.86f),
            1f to background,
            startY = 0f,
            endY = size.height,
        )

        else -> Brush.verticalGradient(
            0f to Color.Black.copy(alpha = 0.24f),
            0.25f to Color.Transparent,
            0.62f to Color.Transparent,
            0.86f to background.copy(alpha = 0.82f),
            1f to background,
            startY = 0f,
            endY = size.height,
        )
    }
    val topLeft = Offset(-bleed, -bleed)
    val area = Size(size.width + 2 * bleed, size.height + 2 * bleed)
    drawRect(vertical, topLeft, area, blendMode = blendMode)
    if (scrim == HeroScrim.WIDE) {
        drawRect(
            Brush.horizontalGradient(
                0f to background.copy(alpha = 0.98f),
                0.32f to background.copy(alpha = 0.92f),
                0.59f to background.copy(alpha = 0.35f),
                1f to Color.Transparent,
                startX = 0f,
                endX = size.width,
            ),
            topLeft,
            area,
            blendMode = blendMode,
        )
    }
}

/**
 * Darkens this node's artwork with the hero [scrim], drawn as one picture with it. Drawn as a sibling, the scrim
 * and the artwork each blend their own partly covered pixel wherever an edge falls between pixels (a page halfway
 * through a swipe, a stretched list), and a line of raw artwork shows along it. Here the scrim paints only where
 * the artwork is (source-atop, in a layer of its own) and reaches past every edge, so it covers each pixel of the
 * artwork exactly as much as the artwork covers it.
 */
internal fun Modifier.heroScrim(scrim: HeroScrim, background: Color): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            drawHeroScrim(scrim, background, bleed = SCRIM_BLEED_PX, blendMode = BlendMode.SrcAtop)
        }

/** How far, in pixels, the scrim reaches past the artwork's edges: past any pixel the edge only partly covers. */
private const val SCRIM_BLEED_PX = 2f

/** The title's TMDB logo, falling back to the name in a bold display face when there is none. */
@Composable
internal fun TitleLogo(
    name: String,
    logoPath: String?,
    large: Boolean,
    centered: Boolean,
    modifier: Modifier = Modifier,
) {
    val logoUrl = tmdbArtworkUrl(logoPath, "w500")
    var logoFailed by remember(logoUrl) { mutableStateOf(false) }
    if (logoUrl != null && !logoFailed) {
        AsyncImage(
            model = logoUrl,
            contentDescription = name,
            contentScale = ContentScale.Fit,
            alignment = if (centered) Alignment.BottomCenter else Alignment.BottomStart,
            onError = { logoFailed = true },
            modifier = modifier
                .widthIn(max = if (large) 380.dp else 280.dp)
                .heightIn(max = if (large) 120.dp else 92.dp),
        )
    } else {
        Text(
            text = name,
            style = (if (large) MaterialTheme.typography.displayMedium else MaterialTheme.typography.displaySmall)
                .copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.8).sp),
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}

/** Tall primary pill with a play disc on the left and a centered label (plus optional subtitle). */
@Composable
internal fun WatchNowPill(label: String, subtitle: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(60.dp),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) {
        Box(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
            Box(
                Modifier.align(Alignment.CenterStart).size(40.dp)
                    .background(MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(
                // Clear the play disc on the left only, so short pills still fit the label.
                Modifier.align(Alignment.Center).padding(start = 44.dp, end = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(label, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.78f),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** Secondary translucent pill (Trailer, Details) that sits next to [WatchNowPill]. */
@Composable
internal fun HeroPillButton(label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}
