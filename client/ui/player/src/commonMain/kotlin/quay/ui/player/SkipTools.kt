package quay.ui.player

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import quay.data.model.MarkerKind
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.action_cancel
import quay.ui.resources.skip_always
import quay.ui.resources.skip_change
import quay.ui.resources.skip_contribute
import quay.ui.resources.skip_contribute_description
import quay.ui.resources.skip_earlier
import quay.ui.resources.skip_edit_credits
import quay.ui.resources.skip_edit_intro
import quay.ui.resources.skip_edit_preview
import quay.ui.resources.skip_edit_recap
import quay.ui.resources.skip_end
import quay.ui.resources.skip_end_here
import quay.ui.resources.skip_later
import quay.ui.resources.skip_remove
import quay.ui.resources.skip_save
import quay.ui.resources.skip_saving
import quay.ui.resources.skip_set_here
import quay.ui.resources.skip_start
import quay.ui.resources.skip_start_here
import quay.ui.resources.skip_try
import quay.ui.shared.tv.tvShowsOwnFocus

/** What the first of the skip tools does now. */
private class SkipToolAction(val label: String, val icon: ImageVector, val onClick: () -> Unit)

/**
 * The SkipDB tools, in the timeline's row after the time. With nothing to set there is one chip, for what is most
 * likely wanted: saving what was just skipped by hand, changing the skip that plays, or starting one here. While a skip
 * is set, that same chip goes on to mark its end and then to play it as it would be skipped, so one key on a remote
 * does it all. At a TV's [width] the editor keeps the action labels and drops their icons to fit in one row.
 */
@Composable
internal fun SkipTools(skips: PlayerSkips, width: Dp) {
    val draft = skips.draft
    val suggestion = skips.suggestion
    val here = skips.here
    val first = when {
        draft != null && draft.endMs == null ->
            SkipToolAction(quayString(Res.string.skip_end_here), Icons.Rounded.ContentCut, skips::markEnd)

        draft != null -> SkipToolAction(quayString(Res.string.skip_try), Icons.Rounded.PlayArrow) { skips.tryOut() }

        suggestion != null -> SkipToolAction(
            quayString(Res.string.skip_always, timestamp(suggestion.first), timestamp(suggestion.last)),
            Icons.Rounded.ContentCut,
            skips::takeSuggestion,
        )

        here != null -> SkipToolAction(editLabel(here.kind), Icons.Rounded.Edit) { skips.edit(here) }

        else -> SkipToolAction(quayString(Res.string.skip_start_here), Icons.Rounded.ContentCut, skips::markStart)
    }
    val labelsOnly = draft?.endMs != null && width < 1100.dp
    val compact = width < 600.dp && draft == null && suggestion == null
    LabelChip(first.label, first.icon.takeUnless { labelsOnly }, first.onClick, compact = compact)
    if (draft != null) SkipDraftTools(skips, draft, labelsOnly)
}

@Composable
private fun editLabel(kind: MarkerKind): String = quayString(
    when (kind) {
        MarkerKind.INTRO -> Res.string.skip_edit_intro
        MarkerKind.RECAP -> Res.string.skip_edit_recap
        MarkerKind.OUTRO -> Res.string.skip_edit_credits
        MarkerKind.PREVIEW, MarkerKind.UNKNOWN -> Res.string.skip_edit_preview
    },
)

/** What there is to do with a skip that is being set, after trying it out. */
@Composable
private fun SkipDraftTools(skips: PlayerSkips, draft: SkipDraft, labelsOnly: Boolean) {
    val end = draft.endMs
    if (end != null) {
        if (draft.changed) {
            val label = quayString(if (skips.saving) Res.string.skip_saving else Res.string.skip_save)
            LabelChip(label, Icons.Rounded.Check.takeUnless { labelsOnly }, { skips.save(contribute = false) })
        }
        if (skips.canContribute && (draft.changed || draft.original?.manual == true)) {
            LabelChip(
                quayString(Res.string.skip_contribute),
                Icons.Rounded.CloudUpload.takeUnless { labelsOnly },
                { skips.save(contribute = true) },
                description = quayString(Res.string.skip_contribute_description),
            )
        }
    }
    val kind = quayString(draft.kind.label)
    val swap = Icons.Rounded.SwapHoriz.takeUnless { labelsOnly }
    LabelChip(kind, swap, skips::nextKind, description = quayString(Res.string.skip_change, kind))
    TimeStepper(quayString(Res.string.skip_start), draft.startMs, move = skips::nudgeStart, setHere = skips::markStart)
    if (end != null) TimeStepper(quayString(Res.string.skip_end), end, move = skips::nudgeEnd, setHere = skips::markEnd)
    if (draft.original?.manual == true) {
        LabelChip(quayString(Res.string.skip_remove), Icons.Rounded.DeleteOutline, skips::remove, compact = true)
    }
    LabelChip(quayString(Res.string.action_cancel), Icons.Rounded.Close, skips::discard, compact = true)
}

/**
 * Where a skip starts or ends ([label], at [atMs]), between buttons that [move] it a little earlier or later; pressing
 * the time sets it to where the video is.
 */
@Composable
private fun TimeStepper(
    label: String,
    atMs: Long,
    move: (later: Boolean) -> Unit,
    setHere: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val time = preciseTimestamp(atMs)
    Row(modifier.playerBackdrop(CircleShape), verticalAlignment = Alignment.CenterVertically) {
        StepperPart(quayString(Res.string.skip_earlier, label), { move(false) }) { ink ->
            Icon(Icons.Rounded.Remove, contentDescription = null, Modifier.size(20.dp), tint = ink)
        }
        StepperPart(quayString(Res.string.skip_set_here, label, time), setHere) { ink ->
            Text(
                "$label $time",
                Modifier.padding(horizontal = 4.dp),
                color = ink,
                maxLines = 1,
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            )
        }
        StepperPart(quayString(Res.string.skip_later, label), { move(true) }) { ink ->
            Icon(Icons.Rounded.Add, contentDescription = null, Modifier.size(20.dp), tint = ink)
        }
    }
}

@Composable
private fun StepperPart(
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (Color) -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val fill = focusFill(source)
    val reveal = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    Box(
        modifier.defaultMinSize(minWidth = ChipHeight, minHeight = ChipHeight)
            .drawBehind { drawRect(playerInk.copy(alpha = fill)) }
            .pointerHoverIcon(PointerIcon.Hand)
            .tvShowsOwnFocus()
            .bringIntoViewRequester(reveal)
            .clickable(source, LocalIndication.current, role = Role.Button) {
                onClick()
                // The first edit can insert Save before this button without moving focus.
                scope.launch {
                    withFrameNanos {}
                    reveal.bringIntoView()
                }
            }
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { content(inkOver(fill)) }
}

/** Says what became of the skip, for a moment. It stands above the tools, so none of them moves. */
@Composable
internal fun SkipNotePill(note: SkipNote, modifier: Modifier = Modifier) {
    Row(
        modifier.heightIn(min = ChipHeight).widthIn(max = NoteMaxWidth)
            .playerBackdrop(RoundedCornerShape(ChipHeight / 2), playerShade)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (note.failed) Icons.Rounded.ErrorOutline else Icons.Rounded.Check,
            contentDescription = null,
            Modifier.size(20.dp),
            tint = playerInk,
        )
        Spacer(Modifier.width(8.dp))
        val text = when {
            note.kind != null -> quayString(note.text, quayString(note.kind.label))
            note.reason != null -> quayString(note.text, note.reason)
            else -> quayString(note.text)
        }
        Text(text, color = playerInk, style = MaterialTheme.typography.labelLarge)
    }
}

private val NoteMaxWidth = 420.dp
