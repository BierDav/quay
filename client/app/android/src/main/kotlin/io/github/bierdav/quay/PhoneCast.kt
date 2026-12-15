package io.github.bierdav.quay

import android.content.Context
import android.util.Log
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.DefaultMediaItemConverter
import androidx.media3.cast.MediaItemConverter
import androidx.media3.cast.RemoteCastPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.mediarouter.app.MediaRouteChooserDialog
import androidx.mediarouter.app.MediaRouteControllerDialog
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.MediaQueueItem
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastState
import com.google.android.gms.cast.framework.CastStateListener
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider

// Chromecast for the phone player. Media3's CastPlayer wraps the ExoPlayer: while a Cast session runs it
// plays on the receiver (moving the item and position over, and back when the session ends), otherwise
// it is the ExoPlayer. The receiver fetches the stream itself, which works because /stream URLs carry
// their token (docs/design.md, Playback); downloads play from the phone and cannot be cast.

/**
 * Cast options for Google's Default Media Receiver. Registered in the manifest
 * (`com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME`).
 */
@UnstableApi
class QuayCastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        .setReceiverApplicationId(DEFAULT_RECEIVER_ID)
        .setResumeSavedSession(false)
        .setEnableReconnectionService(false)
        .setStopReceiverApplicationWhenEndingSession(true)
        .setRemoteToLocalEnabled(true)
        .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null

    private companion object {
        /** Google's Default Media Receiver (CC1AD845): plays HLS with no receiver app of Quay's own. */
        const val DEFAULT_RECEIVER_ID = "CC1AD845"
    }
}

/** Media3's conversion, plus the segment format: Quay packages HLS as fMP4, and receivers assume MPEG-TS. */
@UnstableApi
internal class QuayMediaItemConverter : MediaItemConverter {
    private val default = DefaultMediaItemConverter()

    override fun toMediaQueueItem(mediaItem: MediaItem): MediaQueueItem {
        val item = default.toMediaQueueItem(mediaItem)
        item.media?.writer?.apply {
            setHlsSegmentFormat(HlsSegmentFormat.FMP4)
            setHlsVideoSegmentFormat(HlsSegmentFormat.FMP4)
        }
        return item
    }

    override fun toMediaItem(mediaQueueItem: MediaQueueItem): MediaItem = default.toMediaItem(mediaQueueItem)
}

internal object PhoneCast {
    private const val TAG = "QuayCast"

    /**
     * [local] behind a [CastPlayer] that moves playback to a Cast device while a session runs, or [local]
     * itself where Cast is unavailable (no Google Play services).
     */
    @UnstableApi
    fun player(context: Context, local: ExoPlayer): Player = runCatching {
        val remote = RemoteCastPlayer.Builder(context)
            .setMediaItemConverter(QuayMediaItemConverter())
            .setSeekBackIncrementMs(SKIP_MS)
            .setSeekForwardIncrementMs(SKIP_MS)
            .build()
        CastPlayer.Builder(context).setLocalPlayer(local).setRemotePlayer(remote).build()
    }.onFailure { Log.w(TAG, "Cast unavailable", it) }.getOrDefault(local)

    /** The shared CastContext, or null where Cast is unavailable. */
    fun context(context: Context): CastContext? = runCatching {
        @Suppress("DEPRECATION")
        CastContext.getSharedInstance(context.applicationContext)
    }.onFailure { Log.w(TAG, "Cast unavailable", it) }.getOrNull()

    /** Ends the current Cast session, stopping the receiver. */
    fun stop(context: Context) {
        context(context)?.sessionManager?.endCurrentSession(true)
    }

    private const val SKIP_MS = 10_000L
}

/** Whether Cast devices are around and whether the player is connected to one. */
@Stable
internal class CastAvailability(internal val castContext: CastContext?) {
    var state by mutableStateOf(castContext?.castState ?: CastState.NO_DEVICES_AVAILABLE)
        internal set

    /** Whether a Cast device is on the network (or already connected): show the Cast button. */
    val available: Boolean get() = state != CastState.NO_DEVICES_AVAILABLE

    val connected: Boolean get() = state == CastState.CONNECTED

    val connecting: Boolean get() = state == CastState.CONNECTING

    /** The connected device's name, while connected. */
    val deviceName: String?
        get() = if (connected) castContext?.sessionManager?.currentCastSession?.castDevice?.friendlyName else null
}

@Composable
internal fun rememberCastAvailability(): CastAvailability {
    val context = LocalContext.current
    val availability = remember(context) { CastAvailability(PhoneCast.context(context)) }
    DisposableEffect(availability) {
        val castContext = availability.castContext
        val listener = CastStateListener { availability.state = it }
        castContext?.addCastStateListener(listener)
        castContext?.let { availability.state = it.castState }
        onDispose { castContext?.removeCastStateListener(listener) }
    }
    return availability
}

/**
 * The player's Cast button, only while Cast devices are around: the device picker when not connected,
 * the connected device's controls (volume, stop casting) when connected.
 */
@Composable
internal fun CastButton(availability: CastAvailability, tint: Color, modifier: Modifier = Modifier) {
    if (!availability.available) return
    val context = LocalContext.current
    IconButton(onClick = { showCastDialog(context, availability) }, modifier = modifier) {
        Icon(
            if (availability.connected) Icons.Rounded.CastConnected else Icons.Rounded.Cast,
            contentDescription = when {
                availability.connected -> "Casting to ${availability.deviceName ?: "a device"}"
                availability.connecting -> "Connecting to a Cast device"
                else -> "Cast"
            },
            tint = tint,
        )
    }
}

private fun showCastDialog(context: Context, availability: CastAvailability) {
    val castContext = availability.castContext ?: return
    if (availability.connected) {
        MediaRouteControllerDialog(context, R.style.Theme_Quay_CastDialog).show()
    } else {
        val selector = castContext.mergedSelector ?: return
        MediaRouteChooserDialog(context, R.style.Theme_Quay_CastDialog).apply { routeSelector = selector }.show()
    }
}
