package quay.ui.player

import androidx.compose.runtime.Stable
import quay.data.model.Resolution
import quay.data.video.VideoThumbnails
import quay.player.PlaybackStatus

/**
 * One playback session as the shared player's screen ([PlayerScaffold]) drives it, whatever plays the video: Nucleus
 * on macOS and in the browser ([PlayerSession]), Media3 on Android. What the screen reads is Compose state, so it
 * follows along; [positionMs] too, at least a few times a second.
 */
@Stable
interface PlayerPlayback {
    val title: String
    val episode: String?

    /** A YouTube trailer: it neither resumes nor saves progress, and has nothing to skip. */
    val trailer: Boolean

    /** What playback does, from the shared model every platform uses. */
    val status: PlaybackStatus
    val loading: Boolean get() = status.loading

    /**
     * Why playback stopped, while it does: the player stays open and tries again on its own ([retryAtMs]) until the
     * stream is back; null while it plays.
     */
    val error: String?

    /** When the next try after an [error] starts, in epoch milliseconds; null while one runs and while none failed. */
    val retryAtMs: Long? get() = null
    val positionMs: Long
    val durationMs: Long

    /**
     * The parts of the video on hand to play, in order, which the seeker shows: all that is on disk where the video
     * streams through the stream cache, else what the player has buffered; empty where the player doesn't say.
     */
    val loadedMs: List<LongRange> get() = emptyList()

    /** The video's width over its height, once the stream says; until then the synced metadata's ([preview]). */
    val aspect: Float? get() = null

    /** Whether the video shows frames of its own yet; until then the screen shows the show's cover. */
    val showsVideo: Boolean

    /** Small pictures of the video for the seeker; null while it has none, as a download or a trailer. */
    val thumbnails: VideoThumbnails? get() = null

    /** The audio and subtitle tracks to choose from; [PlayerTrack.selected] marks the chosen ones. */
    val tracks: List<PlayerTrack>

    /** Plays [track] rather than the other tracks of its kind. */
    fun selectTrack(track: PlayerTrack)

    /** Shows no subtitles. */
    fun turnOffSubtitles()

    /** Whether the player picks [kind]'s track by itself, with none chosen; null where it always plays a chosen one. */
    fun automaticTrack(kind: PlayerTrackKind): Boolean? = null

    /** Leaves [kind]'s track to the player again, subtitles turned back on; see [automaticTrack]. */
    fun selectAutomaticTrack(kind: PlayerTrackKind) {}

    /**
     * The resolutions the video can be held to, best first; fewer than two where there is nothing to choose or the
     * player can't be held to one.
     */
    val resolutions: List<Resolution> get() = emptyList()

    /** The one of [resolutions] chosen to play whatever the connection; null while the player picks it by itself. */
    val resolution: Resolution? get() = null

    /** Plays the video in [resolution] from where it is, or leaves it to the player again with null. */
    fun selectResolution(resolution: Resolution?) {}

    var speed: Float
    var volume: Float

    /** Opens the video. */
    fun load()

    /** Pauses when play is wanted (even while it loads), plays otherwise; what every play/pause control does. */
    fun togglePlay()

    /** Plays; after an error it tries again at once rather than waiting for the next try. */
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun seekBy(deltaMs: Long) = seekTo(positionMs + deltaMs)

    /** Told of every seek the user makes with the player's own controls, for the usage data. */
    fun sought(fromMs: Long, toMs: Long) {}

    /** The video's shape from its synced metadata and the show's cover, for before the first frame. */
    suspend fun preview(): PlayerPreview
}

enum class PlayerTrackKind { AUDIO, TEXT }

/**
 * An audio or subtitle track of the video: its [language] (a BCP 47 tag) and [label] as the stream names them, and
 * whether it is the [selected] one. [key] is the player's own handle on it.
 */
class PlayerTrack(
    val kind: PlayerTrackKind,
    val language: String?,
    val label: String?,
    val selected: Boolean,
    val key: Any,
)

/** What the player knows before the stream opens: the video's aspect ratio and the show's cover. */
data class PlayerPreview(val aspect: Float? = null, val coverUrl: String? = null)
