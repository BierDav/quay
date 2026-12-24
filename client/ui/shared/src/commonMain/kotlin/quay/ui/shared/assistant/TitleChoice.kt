package quay.ui.shared.assistant

import kotlinx.coroutines.flow.first
import quay.data.model.EpisodeId
import quay.data.model.ShowEpisode
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.resolveFollowingEpisode
import quay.ui.shared.screens.ContinueWatchingItem
import quay.ui.shared.screens.continueWatching
import quay.ui.shared.screens.resolveShowPlayback
import quay.ui.shared.screens.resolveTitlePlayback
import kotlin.math.abs
import kotlin.time.Duration

/** What an assistant's words for something to play come to; see [chooseTitle]. */
sealed interface TitleChoice {
    /** [request] plays the film, or [episode] of the show; it goes on where the profile left off. */
    data class Ready(val title: TitleSummary, val episode: ShowEpisode?, val request: PlaybackRequest) : TitleChoice

    /** Nothing in the library is called that. */
    data object NoSuchTitle : TitleChoice

    /** Several titles are called that; the caller has to say which. */
    data class SeveralTitles(val titles: List<TitleSummary>) : TitleChoice

    /** A season or an episode of a film was asked for. */
    data class NotAShow(val title: TitleSummary) : TitleChoice

    /** The show has no such season or episode; [seasons] are those it has. */
    data class NoSuchEpisode(val title: TitleSummary, val seasons: List<Int>) : TitleChoice

    /** An episode number alone, of a show with several [seasons]. */
    data class SeasonNeeded(val title: TitleSummary, val seasons: List<Int>) : TitleChoice

    /** The title or the episode is in the library, but has no video to play yet. */
    data class NotAvailable(val title: TitleSummary) : TitleChoice
}

/**
 * What playing [text] starts, a title's ID or its name in any language, with the names shown in [language]: a film, or
 * a show's episode. Without [season] and [episode] that is the one Watch now plays ([resolveShowPlayback]): the one in
 * progress, or the next. A [season] alone narrows the same choice to its episodes.
 */
suspend fun ProfileSyncStore.chooseTitle(
    text: String,
    season: Int? = null,
    episode: Int? = null,
    language: String,
): TitleChoice {
    val found = titlesCalled(text)
    val title = found.singleOrNull()
    return when {
        found.isEmpty() -> TitleChoice.NoSuchTitle
        title == null -> TitleChoice.SeveralTitles(found)
        title.kind == TitleKind.SHOW -> chooseEpisode(title, season, episode, language)
        season != null || episode != null -> TitleChoice.NotAShow(title)
        else -> title.ready(null, resolveTitlePlayback(this, title.id.value, title.called(language)))
    }
}

private suspend fun ProfileSyncStore.chooseEpisode(
    show: TitleSummary,
    season: Int?,
    episode: Int?,
    language: String,
): TitleChoice {
    val episodes = session.database.read { titles().episodes(show.id) }
    val seasons = episodes.map { it.seasonNumber }.distinct()
    val asked = episodes.filter {
        (season == null || it.seasonNumber == season) && (episode == null || it.episodeNumber == episode)
    }
    if (season == null && episode != null && seasons.size > 1) return TitleChoice.SeasonNeeded(show, seasons)
    if (asked.isEmpty() && episodes.isNotEmpty()) return TitleChoice.NoSuchEpisode(show, seasons)
    // A season watched to its end starts over, where the app would offer its last episode again.
    val startOver = season != null && episode == null && watchedToTheEnd(show.id, asked)
    val offered = if (startOver) asked.filter { it.videoId != null }.take(1) else asked
    val request = resolveShowPlayback(this, show.id.value, show.called(language), offered)
        ?.let { if (startOver) it.copy(startPositionSeconds = 0.0) else it }
    return show.ready(asked.firstOrNull { it.id.value == request?.episodeId }, request)
}

/**
 * Whether the last playable of [episodes] was watched, and after all the others. Watched again they stay watched, so
 * it must not stand partway through either; one marked as watched has no position.
 */
private suspend fun ProfileSyncStore.watchedToTheEnd(show: TitleId, episodes: List<ShowEpisode>): Boolean {
    val latest = session.database.read { progress().ofTitle(profileId, show) }
        .filter { row -> episodes.any { it.id == row.episodeId } }.maxByOrNull { it.updatedAt }
    val partway = latest?.durationSeconds?.let { latest.positionSeconds in 1.0..<it * WATCHED_FRACTION } == true
    return latest?.watched == true && !partway && latest.episodeId == episodes.lastOrNull { it.videoId != null }?.id
}

/**
 * Whether the profile watched [here], which stands still on this device, after [there], which does on another: by when
 * their positions were saved last, or, if both are the same video, by which of them stands where it was saved. False if
 * nothing was saved of [there] yet: then it was only just started.
 */
suspend fun ProfileSyncStore.watchedLater(here: PlaybackRequest, there: PlaybackRequest): Boolean {
    suspend fun saved(video: PlaybackRequest) = session.database.read {
        progress().slot(profileId, TitleId(video.titleId), video.episodeId?.let(::EpisodeId))
    }
    val last = saved(there) ?: return false
    fun PlaybackRequest.isOff() = abs((startPositionSeconds ?: 0.0) - last.positionSeconds)
    return when (here.titleId to here.episodeId) {
        there.titleId to there.episodeId -> here.isOff() <= there.isOff()
        else -> saved(here)?.let { it.updatedAt > last.updatedAt } == true
    }
}

private fun TitleSummary.called(language: String) = name.resolve(language, originalTitle)

private fun TitleSummary.ready(episode: ShowEpisode?, request: PlaybackRequest?): TitleChoice =
    if (request == null) TitleChoice.NotAvailable(this) else TitleChoice.Ready(this, episode, request)

/**
 * The titles [text] can mean: the one with that ID, those called exactly that in any language, or else all that a
 * search for it finds. A year after the name ("Home Alone (1990)") picks among titles of the same name.
 */
private suspend fun ProfileSyncStore.titlesCalled(text: String): List<TitleSummary> {
    val asked = text.trim()
    val byId = session.database.read { titles().detail(TitleId(asked)).first() }
    if (byId != null) return listOf(byId.summary)
    val found = searchLibrary(asked)
    if (found.isNotEmpty()) return found.calledExactly(asked).ifEmpty { found }
    val (name, year) = NAME_AND_YEAR.matchEntire(asked)?.destructured ?: return emptyList()
    val fromYear = searchLibrary(name).filter { it.year == year.toInt() }
    return fromYear.calledExactly(name).ifEmpty { fromYear }
}

/**
 * The library's titles that [text] finds by name, the best match first, as the app's own search does offline. Before it
 * finds nothing, it waits up to [wait] for sync.
 */
suspend fun ProfileSyncStore.searchLibrary(text: String, wait: Duration = Duration.ZERO): List<TitleSummary> =
    findTitles(text, MAX_FOUND, wait).map { it.summary }

/** What the profile can go on watching, the last watched first: the app's Continue watching. */
suspend fun ProfileSyncStore.continueWatching(language: String): List<ContinueWatchingItem> =
    session.database.read { titles().started(profileId).first() }.continueWatching(profileId, language)

/**
 * What "continue" starts when nothing is left to play on: the episode after [finished], which just played to its end
 * on some device, or else what the profile watched last and didn't finish. This device may not have heard yet that
 * [finished] was watched, so that never plays again. Null if there is nothing.
 */
suspend fun ProfileSyncStore.goOnAfter(finished: PlaybackRequest?, language: String): PlaybackRequest? =
    finished?.let { resolveFollowingEpisode(this, it, language) }
        ?: continueWatching(language).map { it.title.id.value }.filter { it != finished?.titleId }
            .firstNotNullOfOrNull { (chooseTitle(it, language = language) as? TitleChoice.Ready)?.request }

private fun List<TitleSummary>.calledExactly(name: String): List<TitleSummary> {
    val asked = name.plain()
    return filter { title -> title.names().any { it.plain() == asked } }
}

/** Every name the library knows a title by: German, English and original, each once. */
private fun TitleSummary.names(): List<String> =
    listOfNotNull(name.de, name.en, originalTitle).filter { it.isNotBlank() }.distinct()

/** [this] as someone would say it: without capitals and punctuation. */
private fun String.plain(): String = lowercase().map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("")
    .split(' ').filter { it.isNotEmpty() }.joinToString(" ")

private val NAME_AND_YEAR = Regex("""(.+?)[\s,]*\(?((?:18|19|20)\d{2})\)?""")

/** How far into it the players count a video as watched. */
private const val WATCHED_FRACTION = 0.9

/** More titles than an assistant can read out; a longer list means the search was too short. */
private const val MAX_FOUND = 20
