package io.github.bierdav.quay

import android.view.KeyEvent

/** What a remote or keyboard key does in the player. */
internal enum class PlayerKey {
    TOGGLE,
    PLAY,
    PAUSE,
    SEEK_BACK,
    SEEK_FORWARD,
    REVEAL,
}

/** How far one press of D-pad left or right seeks on a phone's keyboard. */
internal const val PLAYER_KEY_SEEK_MS = 10_000L

/**
 * Maps keys to player actions: play/pause keys and space toggle, rewind and fast-forward seek, Menu shows the
 * controls. On a phone's keyboard OK toggles too, left/right seek and up/down show the controls. On a TV the D-pad
 * and OK are left to the player's controls, which the remote moves through ([PlayerRemote]). Back is left to the
 * activity, so it closes the player as on any Android TV app.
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

    KeyEvent.KEYCODE_DPAD_LEFT -> PlayerKey.SEEK_BACK.takeUnless { tv }

    KeyEvent.KEYCODE_DPAD_RIGHT -> PlayerKey.SEEK_FORWARD.takeUnless { tv }

    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> PlayerKey.REVEAL.takeUnless { tv }

    KeyEvent.KEYCODE_MENU -> PlayerKey.REVEAL

    else -> null
}
