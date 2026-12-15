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

/** How far one press of D-pad left or right seeks. */
internal const val PLAYER_KEY_SEEK_MS = 10_000L

/**
 * Maps remote keys to player actions: OK and play/pause toggle, left/right and rewind/fast-forward seek, up and
 * down show the controls. Back is left to the activity, so it closes the player as on any Android TV app.
 */
internal fun KeyEvent.playerKey(): PlayerKey? = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER,
    KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_SPACE,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_HEADSETHOOK,
    -> PlayerKey.TOGGLE

    KeyEvent.KEYCODE_MEDIA_PLAY -> PlayerKey.PLAY

    KeyEvent.KEYCODE_MEDIA_PAUSE -> PlayerKey.PAUSE

    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> PlayerKey.SEEK_BACK

    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> PlayerKey.SEEK_FORWARD

    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> PlayerKey.REVEAL

    else -> null
}
