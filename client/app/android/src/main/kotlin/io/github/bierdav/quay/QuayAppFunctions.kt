package io.github.bierdav.quay

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionSerializable
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint
import androidx.appfunctions.AppFunctionStringValueConstraint

/** A film or series in the owner's library. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class LibraryTitle(
    /** Names this title in other calls. Not for reading out. */
    val titleId: String,
    /** Whether it is a film or a series. */
    @property:AppFunctionStringValueConstraint(enumValues = [KIND_FILM, KIND_SERIES])
    val kind: String,
    /** Its name in the owner's language. */
    val name: String,
    /** Its other names: in German or English, and the original one. */
    val otherNames: List<String>,
    /** The year it came out. Tells versions of the same name apart. */
    val year: Int?,
    /** Whether there is something to play: false while a film, or every episode of a series, has no video yet. */
    val playable: Boolean,
    /** How many episodes of a series can be played. Null for a film. */
    val playableEpisodes: Int?,
)

/** What a search of the library found. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class LibrarySearchResult(
    /** The titles found, the best match first, at most 20. Never empty. */
    val titles: List<LibraryTitle>,
)

/** A film or series that was started and not finished. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class UnfinishedTitle(
    /** Names this title in other calls. Not for reading out. */
    val titleId: String,
    /** Whether it is a film or a series. */
    @property:AppFunctionStringValueConstraint(enumValues = [KIND_FILM, KIND_SERIES])
    val kind: String,
    /** Its name in the owner's language. */
    val name: String,
    /** The year it came out. */
    val year: Int?,
    /** The episode that plays next, with its name if it has one, such as "S2 E5 · The Letter". Null for a film. */
    val nextEpisode: String?,
    /** How much of the film, or of that episode, was watched, from 0 to 100. */
    val percentWatched: Int,
)

/** The films and series that were started and not finished. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class UnfinishedTitles(
    /** The titles, the one watched last first. Empty if there are none. */
    val titles: List<UnfinishedTitle>,
)

/** A device that videos can play on. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class PlaybackDevice(
    /** Names this device in other calls. Not for reading out. */
    val deviceId: String,
    /** Its name, as its owner gave it. */
    val name: String,
    /**
     * What it is: this phone; another phone or tablet; a television with Quay on it; a computer; a web browser; an
     * Apple TV or other AirPlay television; or a television with Chromecast.
     */
    @property:AppFunctionStringValueConstraint(
        enumValues = [
            DEVICE_THIS_PHONE, DEVICE_PHONE, DEVICE_TV, DEVICE_COMPUTER, DEVICE_BROWSER, DEVICE_AIRPLAY,
            DEVICE_CHROMECAST,
        ],
    )
    val kind: String,
    /** Whether it can start playing now. */
    val reachable: Boolean,
    /** What it plays or has paused now, or null if nothing. */
    val nowPlaying: String?,
    /** What to do so that it can be reached, or null if it can. */
    val whyUnreachable: String?,
)

/** The devices that videos can play on. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class PlaybackDevices(
    /** The devices, this phone first, then those that can be reached now, then those seen before that cannot. */
    val devices: List<PlaybackDevice>,
)

/** What a request to play something came to. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class PlaybackStart(
    /**
     * How far it got. "playing": the device says that the video plays. "requested": the other device took the request,
     * but has not said yet that it plays. "ready_to_open": nothing plays yet; the video starts on this phone as soon
     * as openPlayer is launched.
     */
    @property:AppFunctionStringValueConstraint(enumValues = [START_PLAYING, START_REQUESTED, START_READY_TO_OPEN])
    val status: String,
    /** Names the film or series in other calls. Not for reading out. */
    val titleId: String,
    /** The name of the film or series. */
    val title: String,
    /** The number of the season, or null for a film. */
    val season: Int?,
    /** The number of the episode in its season, or null for a film. */
    val episode: Int?,
    /** The name of the episode, or null for a film or if it has none. */
    val episodeName: String?,
    /** Where it starts, in seconds from the beginning. 0 if it starts from the beginning. */
    val startsAtSeconds: Int,
    /** The name of the device it plays on. */
    val device: String,
    /** Whether that device is this phone. */
    val onThisPhone: Boolean,
    /**
     * Opens the video player on this phone's screen and plays. Only set when it plays on this phone. With the status
     * "ready_to_open" it has to be launched for anything to play.
     */
    val openPlayer: PendingIntent?,
)

/** What plays now, or is paused, and where. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class NowPlaying(
    /**
     * What playback does. "loading": it waits for the video and plays by itself once it has it. "interrupted": it waits
     * for another app that needs the sound for a moment, such as a call. "ended": it played to the end. "failed": it
     * lost the video and tries again by itself. "stopped": it was stopped and its player closed.
     */
    @property:AppFunctionStringValueConstraint(
        enumValues = [
            STATE_PLAYING, STATE_PAUSED, STATE_LOADING, STATE_INTERRUPTED, STATE_ENDED, STATE_FAILED, STATE_STOPPED,
        ],
    )
    val state: String,
    /** Names the film or series in other calls. Not for reading out. */
    val titleId: String,
    /** The name of the film or series. */
    val title: String,
    /** The number of the season, or null for a film. */
    val season: Int?,
    /** The number of the episode in its season, or null for a film. */
    val episode: Int?,
    /** The name of the episode, or null for a film or if it has none. */
    val episodeName: String?,
    /** Where it stands, in seconds from the beginning. */
    val positionSeconds: Int,
    /** How long it is, in seconds, or null while that is not known. */
    val durationSeconds: Int?,
    /** The name of the device it plays on. */
    val device: String,
    /** Whether that device is this phone. */
    val onThisPhone: Boolean,
    /** Brings the video player to the front of this phone's screen and plays. Only set when it plays on this phone. */
    val openPlayer: PendingIntent?,
)

/**
 * What assistants on this phone can do with Quay, through Android's AppFunctions: find a title, play it here or on
 * another device, and control what plays. [Assistant] does the work.
 *
 * The descriptions are read by a language model that knows nothing of Quay, and each function's ID holds this class's
 * name, so renaming either breaks the assistants that call them.
 */
@RequiresApi(Build.VERSION_CODES.BAKLAVA)
@AppFunctionServiceEntryPoint(serviceName = "QuayAppFunctionService", appFunctionXmlFileName = "quay_app_functions")
abstract class QuayAppFunctions : AppFunctionService() {
    private val assistant by lazy { Assistant(application as QuayApplication) }

    /**
     * Searches the films and series in the owner's own library by name. Only what is found here can be played. It
     * matches the beginnings of words in the German, English and original names, not people, genres or plots. Does not
     * play anything.
     *
     * @param query The name or part of it, in German or English, such as "Home Alone". Fewer words find more.
     * @return The titles found.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun searchLibrary(query: String): LibrarySearchResult = assistant.search(query)

    /**
     * Plays a film or an episode of a series from the owner's library, on this phone or on another device. It goes on
     * where the owner left off, on whatever device that was: a film at its last position, a series with the episode in
     * progress or the next one. Give a season, an episode or fromStart only if the owner asked for it.
     *
     * @param title The titleId of a title, or the name of a film or series in German or English. If several titles have
     * that name, the call fails and lists them.
     * @param season The number of the season. Without an episode, its next episode to watch plays.
     * @param episode The number of the episode in its season.
     * @param fromStart Whether to start at the beginning rather than where the owner left off.
     * @param device The device to play on: its deviceId or name, or what it is, such as "television" or "Apple TV".
     * Leave it out to play on this phone.
     * @return What plays, where, and whether it plays already.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun playTitle(
        title: String,
        season: Int? = null,
        episode: Int? = null,
        fromStart: Boolean? = null,
        device: String? = null,
    ): PlaybackStart = assistant.play(title, season, episode, fromStart == true, device)

    /**
     * Goes on with what the owner is watching, without being told its name: what plays or is paused now, on any device,
     * or else what they watched last. With a device, it goes on there: what plays elsewhere moves over at the same
     * position and stops where it was. Use it for requests such as "continue" or "continue on the television".
     *
     * @param device The device to go on with: its deviceId or name, or what it is, such as "television", "Apple TV" or
     * "this phone". Leave it out to go on where it plays now, or on this phone if nothing does.
     * @return What plays, where, and whether it plays already.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun continueWatching(device: String? = null): PlaybackStart = assistant.goOn(device)

    /**
     * Lists the films and series the owner started and did not finish, with the episode that is next. Does not play
     * anything.
     *
     * @return The titles, the one watched last first.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun listUnfinishedTitles(): UnfinishedTitles = assistant.unfinished()

    /**
     * Lists the devices of the owner that videos can play on, such as televisions and computers, and whether each can
     * be reached now.
     *
     * @return The devices.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun listDevices(): PlaybackDevices = assistant.devices()

    /**
     * Tells what plays or is paused now, on this phone or on another of the owner's devices, and where it stands.
     *
     * @return What plays. If nothing does, the call fails.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun getNowPlaying(): NowPlaying = assistant.nowPlaying()

    /**
     * Pauses what plays now, on whichever device it plays. It stays paused until it is told to go on.
     *
     * @return What was paused, and where it stands.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun pausePlayback(): NowPlaying = assistant.pause()

    /**
     * Plays on what is paused now, on the device it is paused on, at the same position. If no player is open any more,
     * the call fails.
     *
     * @return What plays, and where it stands.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun resumePlayback(): NowPlaying = assistant.resume()

    /**
     * Stops what plays now, on whichever device it plays, and closes its player. The position is kept, so it can be
     * continued later.
     *
     * @return What was stopped, and where.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun stopPlayback(): NowPlaying = assistant.stop()

    /**
     * Moves what plays now to another position in the same video. Give either positionSeconds or offsetSeconds.
     *
     * @param positionSeconds The position to go to, in seconds from the beginning.
     * @param offsetSeconds How far to go from the current position, in seconds. Negative goes back.
     * @return What plays, and where it stands now.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun seekPlayback(positionSeconds: Int? = null, offsetSeconds: Int? = null): NowPlaying =
        assistant.seek(positionSeconds, offsetSeconds)
}

/**
 * Takes the functions back on a TV, which has no assistant app of its owner to call them and plays only what it is
 * asked to over Quay Connect. The manifest can tell Android versions apart, but not a TV from a phone.
 */
internal fun withdrawAppFunctions(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return
    context.packageManager.setComponentEnabledSetting(
        ComponentName(context, APP_FUNCTION_SERVICE),
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.DONT_KILL_APP,
    )
}

/** The service generated for [QuayAppFunctions], by name: older Android could not load the class. */
internal const val APP_FUNCTION_SERVICE = "io.github.bierdav.quay.QuayAppFunctionService"

internal const val KIND_FILM = "film"
internal const val KIND_SERIES = "series"

internal const val DEVICE_THIS_PHONE = "this_phone"
internal const val DEVICE_PHONE = "phone"
internal const val DEVICE_TV = "tv"
internal const val DEVICE_COMPUTER = "computer"
internal const val DEVICE_BROWSER = "browser"
internal const val DEVICE_AIRPLAY = "airplay_tv"
internal const val DEVICE_CHROMECAST = "chromecast"

internal const val START_PLAYING = "playing"
internal const val START_REQUESTED = "requested"
internal const val START_READY_TO_OPEN = "ready_to_open"

internal const val STATE_PLAYING = "playing"
internal const val STATE_PAUSED = "paused"
internal const val STATE_LOADING = "loading"
internal const val STATE_INTERRUPTED = "interrupted"
internal const val STATE_ENDED = "ended"
internal const val STATE_FAILED = "failed"
internal const val STATE_STOPPED = "stopped"
