package quay.player

/** What playback is doing, decided the same way on every platform by [playbackStatus]. */
enum class PlaybackPhase {
    /** Opening the stream, or waiting for media (buffering after a seek or a stall): the spinner shows. */
    LOADING,

    /** Frames advance: the clock runs. */
    PLAYING,

    /** Ready and standing still: paused, or held by the platform (e.g. a call took audio focus). */
    PAUSED,

    /** Played to the end. */
    ENDED,

    /**
     * Playback stopped on an error and tries again on its own ([PlaybackRecovery]) for as long as the player stays
     * open; it still wants to play ([PlaybackStatus.playWhenReady]) unless paused meanwhile.
     */
    FAILED,
}

/**
 * The one state every player surface reads: the controls, the loading spinner, Quay Connect's report and the
 * platform's media session (macOS Now Playing, picture in picture, Android's media notification).
 *
 * It keeps what is wanted ([playWhenReady]) apart from what happens ([phase]): a player that is told to play and
 * then stalls on the network still wants to play, so its button offers pause, but it is not [playing], so Now
 * Playing, Connect and the like show it paused rather than run a clock ahead of the picture.
 */
data class PlaybackStatus(
    val phase: PlaybackPhase = PlaybackPhase.LOADING,
    /** Whether play was asked for and not paused since; it resumes on its own once media arrives. */
    val playWhenReady: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
) {
    /** Frames advance: what Connect, Now Playing and media sessions report as playing. */
    val playing: Boolean get() = phase == PlaybackPhase.PLAYING

    /** Waiting for the stream: shows the spinner in place of the play button. */
    val loading: Boolean get() = phase == PlaybackPhase.LOADING

    /**
     * What the play/pause button and a toggle act on: pause while play is wanted, even while it loads or tries again
     * after an error, so it resumes on its own once the stream is back unless paused meanwhile.
     */
    val showsPause: Boolean get() = playWhenReady && phase != PlaybackPhase.ENDED

    /**
     * Whether there is playback for a media session to control: anything but the end. A failure keeps it, since the
     * player stays open and tries again.
     */
    val controllable: Boolean get() = phase != PlaybackPhase.ENDED

    /**
     * What an explicit Play (a Play button, a media key, Connect's resume) does: nothing while play is already
     * wanted, so a redundant Play never restarts a video in its last moments; from the start once it played to
     * the end; otherwise resume where it stands.
     */
    val onPlay: PlayAction
        get() = when {
            showsPause -> PlayAction.NONE

            phase == PlaybackPhase.ENDED || (durationMs > 0 && positionMs >= durationMs - END_SLACK_MS) ->
                PlayAction.RESTART

            else -> PlayAction.RESUME
        }
}

/** See [PlaybackStatus.onPlay]. */
enum class PlayAction {
    /** Already playing or about to; leave it be. */
    NONE,

    /** Play from where it stands. */
    RESUME,

    /** Seek to the start, then play. */
    RESTART,
}

/** How close to the end a paused video counts as played through, for players that don't report the end. */
private const val END_SLACK_MS = 250L

/**
 * Maps what a platform player reports onto [PlaybackStatus]; every backend (Media3 on Android, Nucleus over
 * AVPlayer and the browser's `<video>`) goes through here so they cannot drift apart.
 *
 * @param opening the stream is not open yet (fetching its URL, or the player preparing it).
 * @param failed playback stopped on an error.
 * @param ended the player reached the end.
 * @param buffering the player waits for media where it stands.
 * @param playWhenReady play was asked for and not paused since.
 * @param suppressed the platform holds playback although it is ready and wanted (e.g. transient loss of audio focus).
 */
@Suppress("LongParameterList")
fun playbackStatus(
    opening: Boolean,
    failed: Boolean,
    ended: Boolean,
    buffering: Boolean,
    playWhenReady: Boolean,
    positionMs: Long,
    durationMs: Long,
    suppressed: Boolean = false,
): PlaybackStatus {
    val phase = when {
        failed -> PlaybackPhase.FAILED
        opening || buffering -> PlaybackPhase.LOADING
        ended -> PlaybackPhase.ENDED
        playWhenReady && !suppressed -> PlaybackPhase.PLAYING
        else -> PlaybackPhase.PAUSED
    }
    return PlaybackStatus(
        phase = phase,
        playWhenReady = playWhenReady,
        positionMs = positionMs.coerceAtLeast(0),
        durationMs = durationMs.coerceAtLeast(0),
    )
}
