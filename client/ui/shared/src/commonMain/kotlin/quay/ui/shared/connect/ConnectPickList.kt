package quay.ui.shared.connect

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Airplay
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SelectableMenuItemColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import quay.api.generated.models.ConnectCastReceiver
import quay.api.generated.models.ConnectDevice
import quay.telemetry.Usage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_airplay_kind
import quay.ui.resources.connect_cast_casting_from
import quay.ui.resources.connect_cast_kind

/**
 * Where this device can play, as the open bar and the player's Connect card both list it, each on its own surface
 * ([colors]): the profile's Quay devices, the [selected] one marked, then a section of what it can cast to itself
 * ([cast]). The receivers only another device reaches fold under that device's row, behind an arrow at its end.
 * Picking a device selects it (moving playback there, if any, [QuayConnect.pick]); picking one of its own receivers is
 * [ConnectCastTargets.pick]; picking one under another device casts there through it ([QuayConnect.castVia]).
 * [onPick] follows each pick, to fold the bar or close the card.
 */
@Composable
internal fun ConnectPickList(
    connect: QuayConnect,
    devices: List<ConnectDevice>,
    online: Boolean,
    selected: String?,
    cast: ConnectCastTargets?,
    onPick: () -> Unit,
    modifier: Modifier = Modifier,
    colors: SelectableMenuItemColors = MenuDefaults.selectableItemColors(),
) {
    val own = if (cast != null) cast.targets() else emptyList()
    val through = remember(devices, own) { castThrough(connect.identity.id, devices, own) }
    val throughTargets = through.groupBy { it.device.id }.mapValues { (_, all) -> all.map { it.target() } }
    Column(modifier.testTag(PICK_LIST_TAG)) {
        ConnectDeviceMenu(
            connect,
            devices,
            online,
            selected,
            onPick = { onPick() },
            Modifier.fillMaxWidth(),
            colors,
            through = throughTargets,
            onPickThrough = { target ->
                Usage.feature("cast", "through another device")
                through.firstOrNull { it.id == target.id }?.let { connect.castVia(it.device, it.receiver.id) }
                onPick()
            },
        )
        ConnectCastMenu(
            own,
            pick = { target ->
                Usage.feature("cast", "from this device")
                cast?.pick(target)
                onPick()
            },
            Modifier.fillMaxWidth(),
            colors = colors,
            staggerFrom = devices.count { it.canPlay },
        )
    }
}

/**
 * [ConnectPickList] on the player's Connect card, in the player's [ink] on its dark glass: the same devices, the same
 * selection and the same receivers as the bar, picking the same way. [close] closes the card after a pick.
 */
@Composable
fun ConnectPlayerList(
    connect: QuayConnect,
    cast: ConnectCastTargets?,
    close: () -> Unit,
    ink: Color,
    modifier: Modifier = Modifier,
) {
    val devices by connect.devices.collectAsStateWithLifecycle()
    val online by connect.online.collectAsStateWithLifecycle()
    val optimistic by connect.optimistic.collectAsStateWithLifecycle()
    val remembered by connect.remembered.collectAsStateWithLifecycle()
    val castingHere by connect.castingHere.collectAsStateWithLifecycle()
    val selected = remember(devices, optimistic, remembered, castingHere) { connect.selected()?.id }
    val accent = MaterialTheme.colorScheme.primary
    val colors = MenuDefaults.selectableItemColors(
        containerColor = Color.Transparent,
        textColor = ink,
        leadingIconColor = ink,
        trailingContentColor = accent,
        selectedContainerColor = ink.copy(alpha = PLAYER_SELECTED_ALPHA),
        selectedTextColor = ink,
        selectedLeadingIconColor = ink,
        selectedTrailingContentColor = accent,
    )
    // Secondary lines (status, headers) a step quieter than the ink, still clear on the glass over a bright frame.
    val scheme = MaterialTheme.colorScheme.copy(onSurfaceVariant = ink.copy(alpha = PLAYER_SECONDARY_ALPHA))
    MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography, shapes = MaterialTheme.shapes) {
        ConnectPickList(connect, devices, online, selected, cast, onPick = close, modifier.fillMaxWidth(), colors)
    }
}

/** A receiver only [device] reaches, listed so this device can cast to it through [device]. */
internal class CastThrough(val device: ConnectDevice, val receiver: ConnectCastReceiver) {
    val id: String get() = "${device.id}/${receiver.id}"

    /** Whether [device] casts to it now. */
    val casting: Boolean get() = device.casting == receiver.id

    @Composable
    fun target() = CastTarget(
        id = id,
        name = receiver.name,
        // Under its device's row, which says whom it goes through: what kind it is, or that it plays there now.
        detail = when {
            casting -> quayString(Res.string.connect_cast_casting_from, device.name)
            receiver.kind == ConnectCastReceiver.Kind.AIRPLAY -> quayString(Res.string.connect_airplay_kind)
            else -> quayString(Res.string.connect_cast_kind)
        },
        icon = when {
            receiver.kind == ConnectCastReceiver.Kind.AIRPLAY -> Icons.Rounded.Airplay
            casting -> Icons.Rounded.CastConnected
            else -> Icons.Rounded.Cast
        },
        selected = casting,
        kind = receiver.kind,
    )
}

/**
 * The receivers the profile's other devices reach ([devices] but [self]), each once: one this device reaches itself
 * ([own], the same kind and id or name) is left to its own row, and one several devices reach goes through the first
 * of them, the active one first as the server lists them. Only devices that can play cast for another.
 */
internal fun castThrough(self: String, devices: List<ConnectDevice>, own: List<CastTarget>): List<CastThrough> {
    val ids = own.mapNotNull { t -> t.kind?.let { it to t.id } }.toMutableSet()
    val names = own.mapNotNull { t -> t.kind?.let { it to t.name.trim().lowercase() } }.toMutableSet()
    return buildList {
        for (device in devices) {
            if (device.id == self || !device.canPlay) continue
            for (receiver in device.receivers.orEmpty()) {
                val name = receiver.kind to receiver.name.trim().lowercase()
                if (!ids.add(receiver.kind to receiver.id) || !names.add(name)) continue
                add(CastThrough(device, receiver))
            }
        }
    }
}

internal const val PICK_LIST_TAG = "connect-pick-list"

/** How strongly the selected row is tinted on the player's glass. */
private const val PLAYER_SELECTED_ALPHA = 0.14f

/** The player card's secondary lines, against its ink. */
private const val PLAYER_SECONDARY_ALPHA = 0.85f
