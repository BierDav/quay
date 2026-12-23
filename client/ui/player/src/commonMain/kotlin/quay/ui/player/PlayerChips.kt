package quay.ui.player

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import quay.data.model.MarkerKind
import quay.player.PlaybackPhase
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.player_next_episode
import quay.ui.resources.player_skip_credits
import quay.ui.resources.player_skip_intro
import quay.ui.resources.player_skip_preview
import quay.ui.resources.player_skip_recap
import quay.ui.shared.NextEpisodeState
import quay.ui.shared.tv.tvShowsOwnFocus

/** How tall the timeline's chips are: as tall as an icon button's circle. */
internal val ChipHeight = 40.dp

/** Between the chips in the timeline's row. */
internal val ChipGap = 8.dp

/**
 * A pill of the play button's glass, as tall as an icon button's circle, for the timeline's row; focused, it fills
 * ([focusFill]) and [content] draws in the ink it passes. [progress] of the way it is lighter, for a countdown.
 */
@Composable
internal fun GlassChip(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
    progress: () -> Float = { 0f },
    content: @Composable RowScope.(Color) -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val fill = focusFill(source)
    Row(
        modifier = modifier
            .defaultMinSize(minWidth = ChipHeight, minHeight = ChipHeight)
            .playerBackdrop(CircleShape)
            .drawBehind {
                drawRect(playerInk.copy(alpha = fill))
                val passed = lerp(playerInk, playerFocusedInk, fill).copy(alpha = PROGRESS_ALPHA)
                drawRect(passed, size = Size(size.width * progress(), size.height))
            }
            .pointerHoverIcon(PointerIcon.Hand)
            .tvShowsOwnFocus()
            .clickable(source, LocalIndication.current, role = Role.Button, onClick = onClick)
            .padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) { content(inkOver(fill)) }
}

private const val PROGRESS_ALPHA = 0.32f

/** A [GlassChip] with a label and optional [icon]. In [compact] mode it shows just the icon. */
@Composable
internal fun LabelChip(
    label: String,
    icon: ImageVector?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    description: String = label,
    progress: () -> Float = { 0f },
) {
    GlassChip(
        onClick,
        modifier.semantics { contentDescription = description },
        padding = when {
            icon == null -> PaddingValues(horizontal = 10.dp)
            compact -> PaddingValues(8.dp)
            else -> PaddingValues(start = 12.dp, end = 16.dp)
        },
        progress = progress,
    ) { ink ->
        if (icon != null) {
            Icon(icon, contentDescription = null, Modifier.size(if (compact) 24.dp else 20.dp), tint = ink)
        }
        if (!compact || icon == null) {
            Text(label, color = ink, maxLines = 1, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** What the button at the end of the timeline's row offers. */
internal sealed interface PlayerOffer {
    /** The next episode, in the credits. */
    data class Next(val state: NextEpisodeState) : PlayerOffer

    /** Skipping what plays now. */
    data class Skip(val kind: MarkerKind) : PlayerOffer
}

/**
 * What there is to offer now, and whether what it skips just started ([fresh]): then its button shows without the
 * rest of the HUD, as it does while the next episode counts down and once the video is over.
 */
internal data class PlayerOffering(val offer: PlayerOffer?, val fresh: Boolean)

/** The next episode while the credits offer it, else the skip that playback is in; none while one is being set. */
@Composable
internal fun rememberOffering(playback: PlayerPlayback, next: NextEpisodeState?, skips: PlayerSkips?): PlayerOffering {
    val offer by remember(next, skips) {
        derivedStateOf {
            val skip = skips?.current
            when {
                skips?.editing == true -> null
                next?.visible == true -> PlayerOffer.Next(next)
                skip != null -> PlayerOffer.Skip(skip.kind)
                else -> null
            }
        }
    }
    val fresh by remember(playback, next, skips) {
        derivedStateOf {
            val startMs = when (offer) {
                is PlayerOffer.Next -> next?.creditsStartMs
                is PlayerOffer.Skip -> skips?.current?.startMs
                null -> null
            }
            val counting = offer is PlayerOffer.Next && next != null && next.progress > 0f
            // At the end there is no picture left to keep clear.
            val over = playback.status.phase == PlaybackPhase.ENDED
            offer != null && (counting || over || (startMs != null && playback.positionMs < startMs + OFFER_MS))
        }
    }
    return PlayerOffering(offer, fresh)
}

/** How long into what it skips the button shows on its own. */
internal const val OFFER_MS = 8_000L

/** The button for [offer], filling up as the next episode's countdown runs. */
@Composable
internal fun OfferButton(offer: PlayerOffer, onSkip: () -> Unit, modifier: Modifier = Modifier) {
    val label = quayString(
        when (offer) {
            is PlayerOffer.Next -> Res.string.player_next_episode

            is PlayerOffer.Skip -> when (offer.kind) {
                MarkerKind.INTRO -> Res.string.player_skip_intro
                MarkerKind.RECAP -> Res.string.player_skip_recap
                MarkerKind.OUTRO -> Res.string.player_skip_credits
                MarkerKind.PREVIEW, MarkerKind.UNKNOWN -> Res.string.player_skip_preview
            }
        },
    )
    val next = (offer as? PlayerOffer.Next)?.state
    // One chip for both, so a remote's focus stays on it when the credits' skip becomes the next episode.
    LabelChip(
        label,
        Icons.Rounded.SkipNext,
        onClick = { next?.play() ?: onSkip() },
        modifier = modifier.testTag(if (next != null) NEXT_EPISODE_TAG else SKIP_TAG),
        description = listOfNotNull(label, next?.next?.subtitle).joinToString(", "),
        progress = { next?.progress ?: 0f },
    )
}

const val NEXT_EPISODE_TAG = "next-episode"
const val SKIP_TAG = "skip"
