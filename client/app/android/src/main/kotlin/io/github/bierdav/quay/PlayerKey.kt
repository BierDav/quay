package io.github.bierdav.quay

import android.view.KeyEvent
import quay.ui.shared.tv.RemoteMediaKey

/** What a remote or keyboard key does in the player, whatever has focus: a media key, or showing the controls. */
internal enum class PlayerKey(val media: RemoteMediaKey?) {
    TOGGLE(RemoteMediaKey.PLAY_PAUSE),
    PLAY(RemoteMediaKey.PLAY),
    PAUSE(RemoteMediaKey.PAUSE),
    SEEK_BACK(RemoteMediaKey.REWIND),
    SEEK_FORWARD(RemoteMediaKey.FAST_FORWARD),
    REVEAL(null),
}

/**
 * Maps keys to player actions: play/pause keys and space toggle, rewind and fast-forward seek, Menu shows the
 * controls (from the title-only start too). On a phone's keyboard
 * OK toggles too. The D-pad (a TV remote's, or a keyboard's arrows) is left to the shared player, which seeks and sets
 * the volume with it on a phone and moves through its controls on a TV. Back is left to the activity, so it closes
 * the player as on any Android TV app.
 */
internal fun KeyEvent.playerKey(tv: Boolean): PlayerKey? = when (keyCode) {
    KeyEvent.KEYCODE_SPACE,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_HEADSETHOOK,
    -> PlayerKey.TOGGLE

    KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER,
    KeyEvent.KEYCODE_NUMPAD_ENTER,
    -> PlayerKey.TOGGLE.takeUnless { tv }

    KeyEvent.KEYCODE_MEDIA_PLAY -> PlayerKey.PLAY

    KeyEvent.KEYCODE_MEDIA_PAUSE -> PlayerKey.PAUSE

    KeyEvent.KEYCODE_MEDIA_REWIND -> PlayerKey.SEEK_BACK

    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> PlayerKey.SEEK_FORWARD

    KeyEvent.KEYCODE_MENU -> PlayerKey.REVEAL

    else -> null
}
