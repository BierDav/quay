package quay.desktop.pip

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import quay.ui.i18n.quayString
import quay.ui.player.PlayerIconButton
import quay.ui.player.PlayerIconInk
import quay.ui.resources.Res
import quay.ui.resources.player_pip
import quay.ui.resources.player_return_pip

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
    val label = quayString(if (pip.isActive) Res.string.player_return_pip else Res.string.player_pip)
    PlayerIconButton(label, pip::toggle, modifier) { icon(pip.isActive) }
}

@Composable
internal fun DefaultPictureInPictureIcon() {
    Icon(Icons.Rounded.PictureInPictureAlt, contentDescription = null, tint = PlayerIconInk)
}
