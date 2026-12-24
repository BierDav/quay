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
    /** Its name in the owner's language, which may not be the one searched for. */
    val name: String,
    /** The year it came out. Tells versions of the same name apart. */
    val year: Int?,
    /** Whether there is something to play: false while a film, or every episode of a series, has no video yet. */
    val playable: Boolean,
)

/** What a search of the library found. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class LibrarySearchResult(
    /** The titles found, the best match first, at most 20. Never empty. */
    val titles: List<LibraryTitle>,
)

/** Someone signed in to Quay on this phone, with devices and a watch history of their own. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class PlaybackProfile(
    /** Its name, as Quay shows it. Names this profile in other calls. */
    val name: String,
    /** Whether it is open in Quay now. A call that names no profile is for this one. */
    val isOpen: Boolean,
    /** Whether it is the default. A call that names no profile is for this one while none is open. */
    val isDefault: Boolean,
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
    /** The names of the profiles that can play on it now or, if none can, of those that could before. */
    val profiles: List<String>,
    /** Whether it can start playing now. */
    val reachable: Boolean,
    /** What it plays or has paused now, or null if nothing. */
    val nowPlaying: String?,
    /** What to do so that it can be reached, or null if it can. */
    val whyUnreachable: String?,
)

/** The devices that videos can play on, and the profiles they belong to. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class PlaybackDevices(
    /** The profiles signed in on this phone. */
    val profiles: List<PlaybackProfile>,
    /**
     * The devices of all profiles, each once: this phone first, then those that can be reached now, then those seen
     * before that cannot.
     */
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
    /** Where it starts, in seconds from the beginning. 0 if it starts from the beginning. */
    val startsAtSeconds: Int,
    /** The name of the device it plays on. */
    val device: String,
    /** The name of the profile it plays for, which keeps the position. Give it to control this later. */
    val profile: String,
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
     * lost the video and tries again by itself. "stopped": it was stopped and its player closed. "ready_to_open": it is
     * still paused, because its player is not on this phone's screen; it plays on as soon as openPlayer is launched.
     */
    @property:AppFunctionStringValueConstraint(
        enumValues = [
            STATE_PLAYING, STATE_PAUSED, STATE_LOADING, STATE_INTERRUPTED, STATE_ENDED, STATE_FAILED, STATE_STOPPED,
            STATE_READY_TO_OPEN,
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
    /** Where it stands, in seconds from the beginning. */
    val positionSeconds: Int,
    /** How long it is, in seconds, or null while that is not known. */
    val durationSeconds: Int?,
    /** The name of the device it plays on. */
    val device: String,
    /** The name of the profile it plays for, which keeps the position. Give it to control this later. */
    val profile: String,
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
 *
 * The answers hold what it takes to pick a title, play it and say where it stands, and nothing more about it: no plot,
 * people, ratings, artwork, names of episodes or IDs of other services. Of a profile they hold its name alone.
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
     * @param profile The profile to search as. Leave it out unless the owner named one.
     * @return The titles found.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun searchLibrary(query: String, profile: String? = null): LibrarySearchResult =
        assistant.search(query, profile)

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
     * @param profile Who watches: the name of a profile, if the owner named one. Leave it out otherwise: then it is
     * the profile in use or, for a device that only another profile has, that one. On this phone, naming another
     * profile closes what plays there.
     * @return What plays, where, and whether it plays already.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun playTitle(
        title: String,
        season: Int? = null,
        episode: Int? = null,
        fromStart: Boolean? = null,
        device: String? = null,
        profile: String? = null,
    ): PlaybackStart = assistant.play(title, season, episode, fromStart == true, device, profile)

    /**
     * Goes on with what the owner is watching, without being told its name: what plays or is paused now, on any device,
     * or else what they watched last. After an episode that played to its end, that is the next one. With a device, it
     * goes on there: what plays elsewhere moves over at the same position and stops where it was. Use it for requests
     * such as "continue" or "continue on the television".
     *
     * @param device The device to go on with: its deviceId or name, or what it is, such as "television", "Apple TV" or
     * "this phone". Leave it out to go on where it plays now, or on this phone if nothing does.
     * @param profile Whose watching to go on with: the name of a profile, if the owner named one. Leave it out
     * otherwise: then it is the profile in use or, for a device that only another profile has, that one. On this phone,
     * naming another profile closes what plays there.
     * @return What plays, where, and whether it plays already.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun continueWatching(device: String? = null, profile: String? = null): PlaybackStart =
        assistant.goOn(device, profile)

    /**
     * Lists the profiles signed in to Quay on this phone, one for each person who watches, and the devices that their
     * videos can play on, such as televisions and computers: whose each is and whether it can be reached now.
     *
     * @return The profiles and the devices.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun listDevices(): PlaybackDevices = assistant.devices()

    /**
     * Tells what plays or is paused now, on this phone or on another of the owner's devices, and where it stands.
     *
     * @param device Only what this device plays: its deviceId or name, or what it is. Leave it out for any device.
     * @param profile The profile it plays for, if an earlier answer or the owner named one. Leave it out otherwise:
     * then it is the profile in use or, for a device that only another profile has, that one.
     * @return What plays. If nothing does, the call fails.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun getNowPlaying(device: String? = null, profile: String? = null): NowPlaying =
        assistant.nowPlaying(device, profile)

    /**
     * Pauses what plays now, on whichever device it plays. It stays paused until it is told to go on.
     *
     * @param device Only what this device plays: its deviceId or name, or what it is. Leave it out for any device.
     * @param profile The profile it plays for, if an earlier answer or the owner named one. Leave it out otherwise:
     * then it is the profile in use or, for a device that only another profile has, that one.
     * @return What was paused, and where it stands.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun pausePlayback(device: String? = null, profile: String? = null): NowPlaying =
        assistant.pause(device, profile)

    /**
     * Plays on what is paused now, on the device it is paused on, at the same position. If no player is open any more,
     * the call fails. With the state "ready_to_open" nothing plays yet: launch openPlayer.
     *
     * @param device Only what this device plays: its deviceId or name, or what it is. Leave it out for any device.
     * @param profile The profile it plays for, if an earlier answer or the owner named one. Leave it out otherwise:
     * then it is the profile in use or, for a device that only another profile has, that one.
     * @return What plays, and where it stands.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun resumePlayback(device: String? = null, profile: String? = null): NowPlaying =
        assistant.resume(device, profile)

    /**
     * Stops what plays now, on whichever device it plays, and closes its player. The position is kept, so it can be
     * continued later.
     *
     * @param device Only what this device plays: its deviceId or name, or what it is. Leave it out for any device.
     * @param profile The profile it plays for, if an earlier answer or the owner named one. Leave it out otherwise:
     * then it is the profile in use or, for a device that only another profile has, that one.
     * @return What was stopped, and where.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun stopPlayback(device: String? = null, profile: String? = null): NowPlaying =
        assistant.stop(device, profile)

    /**
     * Moves what plays now to another position in the same video. Give either positionSeconds or offsetSeconds.
     *
     * @param positionSeconds The position to go to, in seconds from the beginning.
     * @param offsetSeconds How far to go from the current position, in seconds. Negative goes back.
     * @param device Only what this device plays: its deviceId or name, or what it is. Leave it out for any device.
     * @param profile The profile it plays for, if an earlier answer or the owner named one. Leave it out otherwise:
     * then it is the profile in use or, for a device that only another profile has, that one.
     * @return What plays, and where it stands now.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun seekPlayback(
        positionSeconds: Int? = null,
        offsetSeconds: Int? = null,
        device: String? = null,
        profile: String? = null,
    ): NowPlaying = assistant.seek(positionSeconds, offsetSeconds, device, profile)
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
internal const val STATE_READY_TO_OPEN = "ready_to_open"
