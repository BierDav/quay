package io.github.bierdav.quay

import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.player.PlaybackPhase
import quay.player.PlaybackStatus
import quay.ui.shared.assistant.TitleChoice
import quay.ui.shared.assistant.names
import quay.ui.shared.connect.WatchPlace
import quay.ui.shared.connect.WatchPlaceKind
import quay.ui.shared.connect.called

/** The title and episode chosen, or the error that says what the caller has to do. */
internal fun TitleChoice.orThrow(asked: String): TitleChoice.Ready = when (this) {
    is TitleChoice.Ready -> this

    TitleChoice.NoSuchTitle -> throw AssistantError.TITLE_NOT_FOUND.because(
        "Nothing in the library is called \"$asked\". Search for part of the name, or for its German or English one.",
    )

    is TitleChoice.SeveralTitles -> throw AssistantError.SEVERAL_TITLES.because(
        "\"$asked\" fits several titles. Call again with the titleId of one: " + titles.joinToString("; ") {
            "${it.called()}, titleId ${it.id.value}"
        } + ".",
    )

    is TitleChoice.NotAShow -> throw AssistantError.NOT_A_SERIES.because(
        "${title.called()} is a film and has no seasons or episodes.",
    )

    is TitleChoice.NoSuchEpisode -> throw AssistantError.EPISODE_NOT_FOUND.because(
        "${title.called()} has no such episode. It has ${seasons.asSeasons()}.",
    )

    is TitleChoice.SeasonNeeded -> throw AssistantError.SEASON_NEEDED.because(
        "${title.called()} has ${seasons.asSeasons()}. Say which season the episode is of.",
    )

    is TitleChoice.NotAvailable -> throw AssistantError.NOT_PLAYABLE.because(
        "${title.called()} is in the library, but there is no video of ${
            if (title.kind == TitleKind.SHOW) "that episode" else "it"
        } to play yet.",
    )
}

private fun List<Int>.asSeasons() = if (size == 1) "season ${first()}" else "the seasons ${joinToString()}"

/** The title by its name and year, which tells it from others of that name. */
private fun TitleSummary.called(): String {
    val name = names().take(2).joinToString(" / ")
    return year?.let { "$name ($it)" } ?: name
}

/** The one place [asked] means, or the error that says which there are; whether it can be reached is not checked. */
internal fun List<WatchPlace>.oneCalled(asked: String): WatchPlace {
    val places = called(asked)
    return when (places.size) {
        1 -> places.single()

        0 -> throw AssistantError.DEVICE_NOT_FOUND.because(
            if (isEmpty()) {
                "No device called \"$asked\" is known. Quay has to be open and signed in on it."
            } else {
                "No device is called \"$asked\". There are: ${joinToString { it.name }}."
            },
        )

        else -> throw AssistantError.SEVERAL_DEVICES.because(
            "\"$asked\" fits several devices. Call again with the deviceId of one: " + places.joinToString("; ") {
                "${it.name}, deviceId ${it.id}"
            } + ".",
        )
    }
}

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

internal fun TitleSummary.asLibraryTitle(language: String): LibraryTitle {
    val shown = name.resolve(language, originalTitle)
    return LibraryTitle(
        titleId = id.value,
        kind = kind.asKind(),
        name = shown,
        otherNames = names() - shown,
        year = year,
        playable = availableCount > 0,
        playableEpisodes = availableCount.takeIf { kind == TitleKind.SHOW },
    )
}
