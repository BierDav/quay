package quay.ui.shared.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import quay.data.model.DynamicRange
import quay.data.model.MediaQuality
import quay.data.model.Resolution
import quay.data.model.SurroundSound
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.title_full_hd
import quay.ui.resources.title_quality_2k
import quay.ui.resources.title_quality_4k
import quay.ui.resources.title_quality_dolby_atmos
import quay.ui.resources.title_quality_dolby_vision
import quay.ui.resources.title_quality_full_hd
import quay.ui.resources.title_quality_hd
import quay.ui.resources.title_quality_hdr
import quay.ui.resources.title_quality_sd
import quay.ui.resources.title_quality_surround
import quay.ui.resources.title_quality_surround_plain

internal const val MEDIA_BADGES_TAG = "media-badges"

/**
 * The hero's picture and sound formats. Keep the outline for [AgeRatingBadge] alone. Short formats have
 * a tonal backing and Dolby names sit directly on the artwork. Wrap from [alignment] on small screens.
 */
@Composable
fun MediaBadges(
    quality: MediaQuality,
    textColor: Color,
    modifier: Modifier = Modifier,
    alignment: Alignment.Horizontal = Alignment.Start,
    textStyle: TextStyle = MaterialTheme.typography.labelMedium,
) {
    if (quality == MediaQuality()) return
    val badge = @Composable { text: String, description: String, dolby: Boolean ->
        MediaBadge(text, description, dolby, textColor, textStyle)
    }
    FlowRow(
        modifier = modifier.testTag(MEDIA_BADGES_TAG),
        horizontalArrangement = Arrangement.spacedBy(12.dp, alignment),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        quality.resolution?.let { badge(it.shortName, quayString(it.description), false) }
        when (quality.dynamicRange) {
            DynamicRange.HDR -> badge("HDR", quayString(Res.string.title_quality_hdr), false)
            DynamicRange.DOLBY_VISION -> badge("Dolby Vision", quayString(Res.string.title_quality_dolby_vision), true)
            null -> Unit
        }
        quality.sound?.let { sound ->
            val layout = sound.layout
            when {
                sound.atmos -> badge("Dolby Atmos", quayString(Res.string.title_quality_dolby_atmos), true)

                layout != null ->
                    badge("Dolby Audio $layout", quayString(Res.string.title_quality_surround, layout), true)

                else -> badge("Dolby Audio", quayString(Res.string.title_quality_surround_plain), true)
            }
        }
    }
}

internal val Resolution.shortName: String
    get() = when (this) {
        Resolution.SD -> "SD"
        Resolution.HD -> "HD"
        Resolution.FULL_HD -> "FHD"
        Resolution.TWO_K -> "2K"
        Resolution.FOUR_K -> "4K"
    }

/** Its name where there is room for words, unlike on a badge. */
@Composable
fun Resolution.displayName(): String =
    if (this == Resolution.FULL_HD) quayString(Res.string.title_full_hd) else shortName

private val Resolution.description
    get() = when (this) {
        Resolution.SD -> Res.string.title_quality_sd
        Resolution.HD -> Res.string.title_quality_hd
        Resolution.FULL_HD -> Res.string.title_quality_full_hd
        Resolution.TWO_K -> Res.string.title_quality_2k
        Resolution.FOUR_K -> Res.string.title_quality_4k
    }

/** Its speakers as people write them, one of them the subwoofer; null for layouts nobody names. */
internal val SurroundSound.layout: String?
    get() = when (channels) {
        6 -> "5.1"
        8 -> "7.1"
        else -> null
    }

@Composable
private fun MediaBadge(text: String, description: String, dolby: Boolean, textColor: Color, textStyle: TextStyle) {
    val backing = if (dolby) {
        Modifier
    } else {
        Modifier.background(textColor.copy(alpha = 0.16f), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp)
    }
    Row(
        modifier = Modifier.clearAndSetSemantics { contentDescription = description }
            .then(backing).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // As tall as the capitals beside it, whatever size the user reads text at.
        if (dolby) DolbySymbol(textColor, with(LocalDensity.current) { (textStyle.fontSize * CAP_HEIGHT).toDp() })
        Text(text, style = textStyle.copy(fontWeight = FontWeight.Bold), color = textColor, maxLines = 1)
    }
}

/** Dolby's symbol, [height] tall: two solid letters D, the second one mirrored, their bows facing each other. */
@Composable
private fun DolbySymbol(color: Color, height: Dp) {
    Canvas(Modifier.size(width = height * SYMBOL_RATIO, height = height)) {
        // Each D is the inner half of an ellipse, a hair apart from the other.
        val bow = (size.width - size.height * SYMBOL_GAP) / 2
        val ellipse = Size(bow * 2, size.height)
        drawArc(color, startAngle = -90f, sweepAngle = 180f, useCenter = true, Offset(-bow, 0f), ellipse)
        drawArc(color, startAngle = 90f, sweepAngle = 180f, useCenter = true, Offset(size.width - bow, 0f), ellipse)
    }
}

/** How tall capitals are, of a font's size. */
private const val CAP_HEIGHT = 0.72f

/** How wide the symbol is, of its height, and how far apart its halves are. */
private const val SYMBOL_RATIO = 1.42f
private const val SYMBOL_GAP = 0.1f
