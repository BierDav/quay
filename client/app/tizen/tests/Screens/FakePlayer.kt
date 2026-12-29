import dotktx.compose.tizen.player.ERROR_CODEC
import dotktx.compose.tizen.player.TvPlayers
import kotlin.concurrent.Volatile
import tvscene.SceneHost
import tvscene.ScenePlayerCommand
import tvscene.ScenePlayerState
import tvscene.SceneTextInput
import tvscene.SceneTrack

/** Of every video. */
internal const val DURATION_MS = 7_200_000L

/** The TV host with a player that has no video: a clock which runs while it plays, two audio and two subtitle tracks. */
internal class FakePlayer : SceneHost {
    /**
     * What the app asked for, such as "seek 90000". The app's player asks from a thread of its own while a test reads this, so each new entry
     * makes a new list. The TV's host has a queue for that.
     */
    @Volatile
    var asked: List<String> = emptyList()
        private set

    /** Where the video shows: "x y width height", or "" while it is hidden. */
    var place = ""
        private set
    var left = false
        private set
    var positionMs = 0L
        private set
    var openPosition = 0L
        private set
    var openHeaders: String? = null
        private set
    var playing = false
        private set
    var volume = 1f
        private set
    var cropped = false
        private set

    /** Fails every stream with surround sound, as a TV without a decoder for it. */
    var stereoOnly = false
    private var refuses = false

    /** Waits for more of the stream, as on a slow connection. */
    var starves = false
    private var request = 0
    private var command = 0L
    private var seek = 0L
    private var audio = 0
    private var subtitle = -1
    private var ticks = 0

    val isOpen: Boolean get() = request != 0

    override fun player(command: ScenePlayerCommand) {
        this.command = command.commandId
        when (command.type) {
            1 -> {
                openPosition = command.positionMs
                openHeaders = command.headers
                asked += "open ${command.url}"
                request = command.requestId
                positionMs = command.positionMs
                playing = command.flag
                seek = 0
                audio = 0
                subtitle = -1
                refuses = stereoOnly && "surround=" in command.url.orEmpty()
            }
            2 -> {
                asked += "close"
                request = 0
                playing = false
            }
            3 -> {
                asked += "play"
                playing = true
            }
            4 -> {
                asked += "pause"
                playing = false
            }
            5 -> {
                asked += "seek ${command.positionMs}"
                positionMs = command.positionMs
                seek = command.commandId
            }
            6 -> audio = command.track
            7 -> subtitle = command.track
            8 -> volume = command.value
        }
    }

    /**
     * The TV's player stops with an error, of one of the kinds in TvPlayer.kt. As the TV's host (PlayerService.Fail) it still says where it
     * stood: the app may read that before it hears of the error, and goes on from there.
     */
    fun fail(kind: Int, message: String) {
        TvPlayers.deliver(
            ScenePlayerState(
                requestId = request, phase = 4, playWhenReady = false, buffering = false, videoWidth = 0, videoHeight = 0,
                selectedAudio = -1, selectedSubtitle = -1, volume = 1f, rate = 1f, positionMs = positionMs, durationMs = DURATION_MS,
                audioTracks = emptyArray(), subtitleTracks = emptyArray(),
                cue = null, error = message, errorKind = kind, commandId = command, seekId = 0,
                bufferedStartMs = 0, bufferedEndMs = 0, isLive = false, seekableStartMs = 0, seekableEndMs = 0,
            ),
        )
        request = 0
        playing = false
        refuses = false
    }

    /** As if it had played until there. */
    fun playedTo(milliseconds: Long) {
        positionMs = milliseconds
    }

    /** How many streams it got so far. */
    val opened: Int get() = asked.count { it.startsWith("open ") }

    /** Once a frame. The TV says how it stands a few times a second. */
    fun frame(milliseconds: Int) {
        if (request == 0) return
        if (refuses) return fail(ERROR_CODEC, "AudioCodecNotSupported")
        if (playing && !starves) positionMs += milliseconds
        ticks++
        if (ticks % 6 != 0) return
        TvPlayers.deliver(
            ScenePlayerState(
                requestId = request, phase = 2, playWhenReady = playing, buffering = starves, videoWidth = 1920, videoHeight = 800,
                selectedAudio = audio, selectedSubtitle = subtitle, volume = 1f, rate = 1f, positionMs = positionMs, durationMs = DURATION_MS,
                audioTracks = arrayOf(SceneTrack(0, "en", "Stereo"), SceneTrack(1, "de", "Stereo")),
                subtitleTracks = arrayOf(SceneTrack(0, "en", null), SceneTrack(1, "de", null)),
                cue = if (subtitle >= 0) "A subtitle\nin two lines" else null, error = null, errorKind = 0, commandId = command, seekId = seek,
                bufferedStartMs = 0, bufferedEndMs = positionMs + 30_000, isLive = false, seekableStartMs = 0, seekableEndMs = 0,
            ),
        )
    }

    override fun videoRect(mode: Int, x: Int, y: Int, width: Int, height: Int) {
        place = if (mode == 2) "" else "$x $y $width $height"
        cropped = mode == 3
    }

    override fun log(level: Int, message: String) = println("      log $level: $message")

    override fun exit() {
        left = true
    }

    override fun openBrowser(url: String) = Unit

    override fun textInput(request: SceneTextInput) = Unit
}
