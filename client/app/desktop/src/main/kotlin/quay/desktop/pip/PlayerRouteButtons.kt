package quay.desktop.pip

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Airplay
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpRect
import quay.ui.player.PlayerIconButton
import quay.ui.player.PlayerIconInk

/**
 * The player's picture in picture button (a [PlayerIconButton]): into the floating panel, or back. Draws
 * nothing where picture in picture is unavailable. [icon] draws the icon, given whether the video is in the
 * panel. Meant for `PlayerScreen`'s `actions` slot.
 */
@Composable
internal fun PictureInPictureButton(
    pip: MacPictureInPicture,
    modifier: Modifier = Modifier,
    icon: @Composable (active: Boolean) -> Unit = { DefaultPictureInPictureIcon() },
) {
    if (!pip.isSupported) return
    val label = if (pip.isActive) "Return from picture in picture" else "Picture in picture"
    PlayerIconButton(label, pip::toggle, modifier) { icon(pip.isActive) }
}

/**
 * The player's AirPlay button (a [PlayerIconButton]), which opens the system's AirPlay menu under itself.
 * Draws nothing where AirPlay is unavailable or, unless [alwaysShow], while no receiver is around. [icon]
 * draws the icon, given whether the video plays over AirPlay.
 */
@Composable
internal fun AirPlayButton(
    airPlay: MacAirPlay,
    modifier: Modifier = Modifier,
    alwaysShow: Boolean = false,
    icon: @Composable (active: Boolean) -> Unit = { DefaultAirPlayIcon() },
) {
    val wanted = alwaysShow || airPlay.routesAvailable || airPlay.isActive
    if (!airPlay.isSupported || !wanted) return
    var bounds by remember { mutableStateOf(Rect.Zero) }
    val density = LocalDensity.current
    val open = {
        with(density) {
            airPlay.showPicker(DpRect(bounds.left.toDp(), bounds.top.toDp(), bounds.right.toDp(), bounds.bottom.toDp()))
        }
        Unit
    }
    PlayerIconButton("AirPlay", open, modifier.onGloballyPositioned { bounds = it.boundsInWindow() }) {
        icon(airPlay.isActive)
    }
}

@Composable
internal fun DefaultPictureInPictureIcon() {
    Icon(Icons.Rounded.PictureInPictureAlt, contentDescription = null, tint = PlayerIconInk)
}

@Composable
internal fun DefaultAirPlayIcon() {
    Icon(Icons.Rounded.Airplay, contentDescription = null, tint = PlayerIconInk)
}
