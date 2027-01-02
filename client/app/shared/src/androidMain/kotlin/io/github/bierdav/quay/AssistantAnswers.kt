package io.github.bierdav.quay

import android.os.Build
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.player.PlaybackPhase
import quay.player.PlaybackStatus
import quay.ui.shared.assistant.AskedProfile
import quay.ui.shared.assistant.TitleChoice
import quay.ui.shared.connect.WatchPlace
import quay.ui.shared.connect.WatchPlaceKind
import quay.ui.shared.connect.called
import quay.ui.shared.screens.ProfileChoice

/** The title and episode chosen, or the error that says what the caller has to do, with names in [language]. */
internal fun TitleChoice.orThrow(asked: String, language: String): TitleChoice.Ready = when (this) {
    is TitleChoice.Ready -> this

    TitleChoice.NoSuchTitle -> throw AssistantError.TITLE_NOT_FOUND.because(
        "Nothing in the library is called \"$asked\". Search for part of the name, or for its German or English one.",
    )

    is TitleChoice.SeveralTitles -> throw AssistantError.SEVERAL_TITLES.because(
        "\"$asked\" fits several titles. Call again with the titleId of one: " + titles.joinToString("; ") {
            "${it.called(language)}, titleId ${it.id.value}"
        } + ".",
    )

    is TitleChoice.NotAShow -> throw AssistantError.NOT_A_SERIES.because(
        "${title.called(language)} is a film and has no seasons or episodes.",
    )

    is TitleChoice.NoSuchEpisode -> throw AssistantError.EPISODE_NOT_FOUND.because(
        "${title.called(language)} has no such episode. It has ${seasons.asSeasons()}.",
    )

    is TitleChoice.SeasonNeeded -> throw AssistantError.SEASON_NEEDED.because(
        "${title.called(language)} has ${seasons.asSeasons()}. Say which season the episode is of.",
    )

    is TitleChoice.NotAvailable -> throw AssistantError.NOT_PLAYABLE.because(
        "${title.called(language)} is in the library, but there is no video of ${
            if (title.kind == TitleKind.SHOW) "that episode" else "it"
        } to play yet.",
    )
}

/**
 * The profile the request is for, or the error that says which there are. [asked] is the profile or device it named,
 * [all] are the profiles signed in here.
 */
internal fun AskedProfile.orThrow(asked: String, all: List<ProfileChoice>): ProfileChoice = when (this) {
    is AskedProfile.One -> profile

    AskedProfile.NoSuchProfile -> throw AssistantError.PROFILE_NOT_FOUND.because(
        "No profile is called \"$asked\". There are: ${all.names()}.",
    )

    is AskedProfile.SeveralProfiles -> throw AssistantError.SEVERAL_PROFILES.because(
        "\"$asked\" fits several profiles. Call again with the profile of one: ${profiles.names()}.",
    )

    is AskedProfile.SeveralOwners -> throw AssistantError.SEVERAL_PROFILES.because(
        "Several profiles have \"$asked\". Ask whose to use and call again with that profile: ${profiles.names()}.",
    )

    is AskedProfile.NoSuchDevice -> throw noDevice(asked, places)

    AskedProfile.NotChosen -> throw AssistantError.PROFILE_NOT_CHOSEN.because(
        "Several people use Quay on this phone, and none of their profiles is open or the default. Ask who is " +
            "watching and call again with that profile: ${all.names()}.",
    )
}

private fun List<ProfileChoice>.names() = joinToString { it.name }

private fun List<Int>.asSeasons() = if (size == 1) "season ${first()}" else "the seasons ${joinToString()}"

/** The title by its name and year, which tells it from others of that name. */
private fun TitleSummary.called(language: String): String {
    val shown = name.resolve(language, originalTitle)
    return year?.let { "$shown ($it)" } ?: shown
}

/** The one place [asked] means, or the error that says which there are; whether it can be reached is not checked. */
internal fun List<WatchPlace>.oneCalled(asked: String): WatchPlace {
    val places = called(asked)
    return when (places.size) {
        1 -> places.single()

        0 -> throw noDevice(asked, this)

        else -> throw AssistantError.SEVERAL_DEVICES.because(
            "\"$asked\" fits several devices. Call again with the deviceId of one: " + places.joinToString("; ") {
                "${it.name}, deviceId ${it.id}"
            } + ".",
        )
    }
}

private fun noDevice(asked: String, places: List<WatchPlace>) = AssistantError.DEVICE_NOT_FOUND.because(
    if (places.isEmpty()) {
        "No device called \"$asked\" is known. Quay has to be open and signed in on it."
    } else {
        "No device is called \"$asked\". There are: ${places.map { it.name }.distinct().joinToString()}."
    },
)

/** What to do so that this place can be reached; null when it can. */
internal fun WatchPlace.whyUnreachable(): String? = when {
    reachable -> null

    // Listed but unable to play: a television whose Quay isn't in front, or a phone.
    device != null -> "Quay is not open on it. Open Quay there."

    kind == WatchPlaceKind.AIRPLAY || kind == WatchPlaceKind.CHROMECAST ->
        "It plays through ${through ?: "a computer"}. Open Quay there, in the same network as the television."

    kind == WatchPlaceKind.TV -> "It is off or not connected. Turn it on and open Quay on it."

    else -> "Quay is not open on it, or it is not connected. Open Quay there."
}

internal fun WatchPlaceKind.asDeviceKind(): String = when (this) {
    WatchPlaceKind.PHONE -> DEVICE_PHONE
    WatchPlaceKind.TV -> DEVICE_TV
    WatchPlaceKind.COMPUTER -> DEVICE_COMPUTER
    WatchPlaceKind.BROWSER -> DEVICE_BROWSER
    WatchPlaceKind.AIRPLAY -> DEVICE_AIRPLAY
    WatchPlaceKind.CHROMECAST -> DEVICE_CHROMECAST
}

/** How far this phone's player got after it was told to play on, in the words of [PlaybackStart.status]. */
internal fun PlaybackStatus.asStart(): String = if (playing) START_PLAYING else START_READY_TO_OPEN

/**
 * Whether playing on now is what the viewer means: they see the player ([inView]) or it plays on a TV ([casting]).
 * Hidden behind another app it would be sound alone, so there it plays on once it is opened.
 */
internal fun PlaybackStatus.mayPlayOn(inView: Boolean, casting: Boolean): Boolean = showsPause || inView || casting

/**
 * Whether the media session of a phone's player is kept so that assistants can tell the viewer's own pause from
 * anything else that stops the picture. Without app functions there are none to tell, and a TV's home screen reads the
 * session its own way: there it stays as it always was.
 */
internal fun sessionTellsPauses(tv: Boolean, sdk: Int = Build.VERSION.SDK_INT): Boolean =
    !tv && sdk >= Build.VERSION_CODES.BAKLAVA

/** What this phone's player does, in the words of [NowPlaying.state]. */
internal fun PlaybackStatus.asState(): String = when (phase) {
    PlaybackPhase.PLAYING -> STATE_PLAYING

    // Held by Android while another app has the sound, it plays on by itself; paused, it doesn't.
    PlaybackPhase.PAUSED -> if (playWhenReady) STATE_INTERRUPTED else STATE_PAUSED

    PlaybackPhase.LOADING -> if (playWhenReady) STATE_LOADING else STATE_PAUSED

    PlaybackPhase.ENDED -> STATE_ENDED

    PlaybackPhase.FAILED -> if (playWhenReady) STATE_FAILED else STATE_PAUSED
}

internal fun TitleKind.asKind(): String = if (this == TitleKind.SHOW) KIND_SERIES else KIND_FILM

internal fun TitleSummary.asLibraryTitle(language: String) = LibraryTitle(
    titleId = id.value,
    kind = kind.asKind(),
    name = name.resolve(language, originalTitle),
    year = year,
    playable = availableCount > 0,
)
