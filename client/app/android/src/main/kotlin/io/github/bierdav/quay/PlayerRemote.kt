package io.github.bierdav.quay

import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Whether a TV remote drives the player: its D-pad moves focus through the controls, which show where it is. */
@Suppress("CompositionLocalAllowlist") // Every control in the player, down to the panel's chips, shows focus for it.
internal val LocalPlayerRemote = staticCompositionLocalOf { false }

/**
 * Where the remote's focus goes in the player. While the controls are hidden the [video] holds it; the D-pad then
 * brings the controls up on [play] or the [seeker], and from there it moves through them along fixed paths: up to
 * the top bar, down to the seeker.
 */
internal class PlayerFocus {
    val video = FocusRequester()
    val play = FocusRequester()
    val seeker = FocusRequester()
    val tracks = FocusRequester()
    val settings = FocusRequester()
    val skip = FocusRequester()
}

/**
 * On a TV, what holds the remote's focus while the controls are hidden. OK plays or pauses and brings the controls up
 * on play/pause; left and right bring them up on the seeker, up and down on play/pause. It can't take focus while
 * the controls show, so moving through them never lands on it.
 */
@Composable
internal fun RemoteVideoTarget(
    focus: PlayerFocus,
    controlsShown: Boolean,
    onOk: () -> Unit,
    showControls: (FocusRequester) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .focusRequester(focus.video)
            .focusProperties { canFocus = !controlsShown }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val target = remoteTarget(event, focus) ?: return@onKeyEvent false
                if (event.key.isOk) onOk()
                showControls(target)
                true
            }
            .focusable(),
    )
}

private val Key.isOk get() = this == Key.DirectionCenter || this == Key.Enter || this == Key.NumPadEnter

private fun remoteTarget(event: KeyEvent, focus: PlayerFocus): FocusRequester? = when (event.key) {
    Key.DirectionLeft, Key.DirectionRight -> focus.seeker
    Key.DirectionUp, Key.DirectionDown -> focus.play
    else -> focus.play.takeIf { event.key.isOk }
}

/**
 * Play/pause under a remote ([focus] not null): up to the top bar, down and left to the seeker, right to Skip intro
 * while it shows and to the seeker otherwise.
 */
internal fun Modifier.remotePlayPaths(focus: PlayerFocus?, skipShown: Boolean): Modifier {
    if (focus == null) return this
    return focusRequester(focus.play).focusProperties {
        up = focus.tracks
        down = focus.seeker
        left = focus.seeker
        right = if (skipShown) focus.skip else focus.seeker
    }
}

/** The seeker under a remote ([focus] not null): up to play/pause while it shows, and nowhere further down. */
internal fun Modifier.remoteSeekerPaths(focus: PlayerFocus?, playShown: Boolean): Modifier {
    if (focus == null) return this
    return focusRequester(focus.seeker).focusProperties {
        up = if (playShown) focus.play else FocusRequester.Default
        down = FocusRequester.Cancel
    }
}

/** Gives [target] focus once the controls it is in have composed, or [fallback] if it isn't there (still loading). */
internal suspend fun focusAfterLayout(target: FocusRequester, fallback: FocusRequester) {
    // One frame composes the controls, the next attaches their focus targets.
    withFrameNanos {}
    withFrameNanos {}
    if (!target.requestFocus()) fallback.requestFocus()
}

/**
 * Under a remote, a ring around [shape] while [interaction] has focus: Material's own focus tint is too faint to
 * see from the couch. [gap] keeps it apart from an element as light as the ring.
 */
@Composable
internal fun Modifier.remoteFocusRing(interaction: InteractionSource, shape: Shape, gap: Dp = 0.dp): Modifier {
    if (!LocalPlayerRemote.current) return this
    val focused by interaction.collectIsFocusedAsState()
    return border(2.dp, if (focused) playerInk else Color.Transparent, shape).padding(gap)
}
