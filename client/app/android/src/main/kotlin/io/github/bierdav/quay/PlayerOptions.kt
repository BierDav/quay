package io.github.bierdav.quay

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import java.util.Locale

@Composable
internal fun PlayerOptions(playback: PhonePlayback, intro: IntroInterval?, onDismiss: () -> Unit) {
    val player = playback.player
    val tracks = playback.tracks
    var speed by remember { mutableStateOf(player.playbackParameters.speed) }
    var selection by remember(tracks) { mutableStateOf(player.trackSelectionParameters) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Playback settings") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                for ((type, label) in listOf(C.TRACK_TYPE_AUDIO to "Audio", C.TRACK_TYPE_TEXT to "Subtitles")) {
                    TrackOptions(
                        label = label,
                        groups = tracks.groups.filter { it.type == type },
                        disabled = type in selection.disabledTrackTypes,
                        override = selection.overrides.values.firstOrNull { it.type == type },
                        canDisable = type == C.TRACK_TYPE_TEXT,
                        onChoose = { track, off ->
                            selection = selection.buildUpon().clearOverridesOfType(type)
                                .setTrackTypeDisabled(type, off)
                                .apply { if (track != null) setOverrideForType(track) }
                                .build()
                            player.trackSelectionParameters = selection
                        },
                    )
                }
                Text("Speed", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
                Column(Modifier.selectableGroup()) {
                    for (rate in listOf(0.75f, 1f, 1.25f, 1.5f, 2f)) {
                        Choice(if (rate == 1f) "Normal" else rate.toString() + "×", speed == rate, onClick = {
                            player.setPlaybackSpeed(rate)
                            speed = rate
                        })
                    }
                }
                IntroOptions(playback, intro)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun IntroOptions(playback: PhonePlayback, intro: IntroInterval?, modifier: Modifier = Modifier) {
    Column(modifier.padding(top = 12.dp)) {
        Text("Intro", style = MaterialTheme.typography.titleSmall)
        if (intro?.manual == false) Text("Timing from SkipDB", style = MaterialTheme.typography.bodySmall)
        playback.introMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        TextButton(onClick = playback::markIntroStart, enabled = !playback.introSaving) {
            Text(if (playback.introStart == null) "Mark start here" else "Move start here")
        }
        if (playback.introStart != null) {
            TextButton(onClick = playback::markIntroEnd, enabled = !playback.introSaving) { Text("Mark end here") }
        }
        if (intro?.manual == true) {
            TextButton(onClick = playback::clearIntro, enabled = !playback.introSaving) { Text("Remove custom intro") }
        }
    }
}

private data class TrackChoice(val group: Tracks.Group, val index: Int, val label: String)

@Composable
private fun TrackOptions(
    label: String,
    groups: List<Tracks.Group>,
    disabled: Boolean,
    override: TrackSelectionOverride?,
    canDisable: Boolean,
    onChoose: (TrackSelectionOverride?, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val choices = groups.flatMap { group ->
        (0 until group.length).filter(group::isTrackSupported).map { index ->
            TrackChoice(group, index, group.getTrackFormat(index).trackLabel())
        }
    }
    if (choices.isEmpty()) return
    Column(modifier.selectableGroup()) {
        Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 10.dp))
        Choice("Automatic", override == null && !disabled, onClick = { onChoose(null, false) })
        if (canDisable) Choice("Off", disabled, onClick = { onChoose(null, true) })
        choices.forEachIndexed { index, choice ->
            val selected = !disabled && override?.mediaTrackGroup == choice.group.mediaTrackGroup &&
                choice.index in override.trackIndices
            val duplicates = choices.count { it.label == choice.label }
            val name = if (duplicates > 1 || choice.label.isEmpty()) {
                listOf(choice.label, "Track " + (index + 1)).filter(String::isNotEmpty).joinToString(" · ")
            } else {
                choice.label
            }
            Choice(name, selected, onClick = {
                onChoose(TrackSelectionOverride(choice.group.mediaTrackGroup, choice.index), false)
            })
        }
    }
}

private fun Format.trackLabel(): String {
    val languageName = language?.takeUnless { it == "und" }?.let { Locale.forLanguageTag(it).displayLanguage }.orEmpty()
    val trackName = label?.takeUnless { it.matches(Regex("audio_\\d+")) }.orEmpty()
    return listOf(languageName, trackName).filter(String::isNotBlank).distinct().joinToString(" · ")
}

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, modifier = Modifier.padding(end = 14.dp))
        Text(label)
    }
}
