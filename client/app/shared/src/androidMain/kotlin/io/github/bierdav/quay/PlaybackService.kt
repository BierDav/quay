package io.github.bierdav.quay

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import io.github.bierdav.quay.shared.R

/**
 * Android's media notification and lock screen controls for the open player: title, show, artwork, play and pause,
 * seeking and progress, all drawn by Media3 from the [MediaSession] that [PhonePlaybackActivity] owns. Media3 keeps
 * the service in the foreground (type mediaPlayback) while it plays, so audio goes on in the background and in
 * picture in picture, and lets it drop out of the foreground when paused.
 *
 * The activity owns the player and its session: it [show]s the session while there is something to control and
 * [hide]s it when playback ends, fails or the player closes, which takes the notification away and stops the
 * service. Media notifications are exempt from Android 13's notification permission, so this needs no prompt of
 * its own; MainActivity asks for the permission for downloads.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(CHANNEL_ID)
                .setChannelName(R.string.playback_channel_name)
                .setNotificationId(NOTIFICATION_ID)
                .build(),
        )
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER)
        running = this
        val session = shown
        if (session == null) stopSelf() else addSession(session)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = shown

    override fun onDestroy() {
        // The activity releases the session; it only leaves the service here.
        if (running === this) running = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "QuayPlaybackService"
        private const val CHANNEL_ID = "quay_playback"
        private const val NOTIFICATION_ID = 1001

        /** The session the notification controls; set on the main thread only. */
        private var shown: MediaSession? = null
        private var running: PlaybackService? = null

        /** Shows [session] in the media notification, starting the service if it isn't running. */
        fun show(context: Context, session: MediaSession) {
            shown = session
            val service = running
            if (service != null) {
                if (!service.isSessionAdded(session)) service.addSession(session)
                return
            }
            try {
                context.startService(Intent(context, PlaybackService::class.java))
            } catch (refused: IllegalStateException) {
                // Started from the background; the notification comes back once the player is in front again.
                Log.w(TAG, "Could not start the playback service", refused)
            }
        }

        /** Takes [session] out of the media notification; the service stops once it has nothing to show. */
        fun hide(session: MediaSession) {
            if (shown === session) shown = null
            val service = running ?: return
            if (service.isSessionAdded(session)) service.removeSession(session)
            if (service.sessions.isEmpty()) service.stopSelf()
        }
    }
}

/**
 * What controllers outside Quay may do with the player's session: the media notification, system UI, the lock
 * screen, Bluetooth and other apps get transport controls (play, pause, seeking, volume) and what plays, but not
 * the queue. Swapping or clearing the item, or stopping the player, stays Quay's own, so [PhonePlayback] keeps
 * saving progress against the title it opened. Quay itself drives the player directly, not through the session.
 */
@OptIn(UnstableApi::class)
internal object PlaybackSessionCallback : MediaSession.Callback {
    private val controls = Player.Commands.Builder().addAll(
        Player.COMMAND_PLAY_PAUSE,
        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
        Player.COMMAND_SEEK_TO_PREVIOUS,
        Player.COMMAND_SEEK_BACK,
        Player.COMMAND_SEEK_FORWARD,
        Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
        Player.COMMAND_GET_TIMELINE,
        Player.COMMAND_GET_METADATA,
        Player.COMMAND_GET_AUDIO_ATTRIBUTES,
        Player.COMMAND_GET_VOLUME,
        Player.COMMAND_GET_DEVICE_VOLUME,
        Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
        Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
    ).build()

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult = MediaSession.ConnectionResult.AcceptedResultBuilder(session)
        .setAvailablePlayerCommands(controls)
        .build()
}
