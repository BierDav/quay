package quay.ui.tv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.TitleRatingsOutputBody
import quay.data.db.WatchProgress
import quay.data.model.EpisodeId
import quay.data.model.MediaQuality
import quay.data.model.PlayableVideo
import quay.data.model.ShowEpisode
import quay.data.model.TitleKind
import quay.data.model.VideoProcessing
import quay.telemetry.Usage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.card_play
import quay.ui.resources.card_resume
import quay.ui.resources.title_episode
import quay.ui.resources.title_minutes
import quay.ui.resources.title_more_like_this
import quay.ui.resources.title_season
import quay.ui.resources.title_trailer
import quay.ui.resources.title_watched
import quay.ui.resources.tv_loading
import quay.ui.resources.tv_not_available
import quay.ui.resources.tv_not_available_yet
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.ReportTitleOpened
import quay.ui.shared.restore.PageItemKeys
import quay.ui.shared.restore.rememberPageListState
import quay.ui.shared.restore.rememberPageSeason
import quay.ui.shared.screens.MediaBadges
import quay.ui.shared.screens.TitlePreferenceButton
import quay.ui.shared.screens.TitlePreferenceState
import quay.ui.shared.screens.TitleRatingsRow
import quay.ui.shared.screens.TitleScreenData
import quay.ui.shared.screens.ageRatingText
import quay.ui.shared.screens.contentLanguage
import quay.ui.shared.screens.dislikeButton
import quay.ui.shared.screens.episodeCode
import quay.ui.shared.screens.episodeReleaseLabel
import quay.ui.shared.screens.importCatalogItem
import quay.ui.shared.screens.launchTrailer
import quay.ui.shared.screens.likeButton
import quay.ui.shared.screens.processingText
import quay.ui.shared.screens.rememberTitlePreferenceState
import quay.ui.shared.screens.rememberTitleRatings
import quay.ui.shared.screens.rememberTitleReviews
import quay.ui.shared.screens.rememberTitleScreenData
import quay.ui.shared.screens.rememberTitleTrailer
import quay.ui.shared.screens.resolveNextEpisode
import quay.ui.shared.screens.watchedButton
import quay.ui.shared.screens.watchlistButton
import quay.ui.shared.titleArtworkUrl
import quay.ui.shared.tmdbArtworkUrl
import quay.ui.shared.tv.TvLazyRow
import quay.ui.shared.tv.tvShowWhole

internal const val TITLE_INITIAL_FOCUS = "title-play"

/**
 * The main button of a title page: what it says, how far along it is, and what it plays; [note] says what else is
 * going on, such as a replacement video still processing.
 */
internal data class TitleAction(
    val label: String,
    val progress: Float?,
    val play: (() -> Unit)?,
    val note: String? = null,
)

private fun WatchProgress.fraction(): Float? = durationSeconds?.takeIf { it > 0.0 }
    ?.let { (positionSeconds / it).toFloat().coerceIn(0f, 1f) }

private fun WatchProgress?.inProgress() = this != null && positionSeconds > 0.0 && !watched

/**
 * A title's 10-foot detail page: artwork, overview and Play/Resume, then seasons and episodes for shows, reviews and
 * recommendations.
 */
@Composable
internal fun TvTitleScreen(
    titleId: String,
    session: TvSession,
    focus: TvFocusMemory,
    onOpenTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val data = rememberTitleScreenData(titleId, session.store, session.library)
    val platform = session.platform
    val language = contentLanguage()
    val openRecommendation = rememberOpenRecommendation(platform, onOpenTitle)
    val summary = data.title?.summary
    val name = summary?.let { it.name.resolve(language, it.originalTitle) }.orEmpty()
    val show = summary?.kind == TitleKind.SHOW
    ReportTitleOpened(titleId, name)
    val episodeProgress = remember(data.progress) {
        data.progress.mapNotNull { row -> row.episodeId?.let { it to row } }.toMap()
    }
    val nextEpisode = remember(data.episodes, episodeProgress) {
        resolveNextEpisode(data.episodes, episodeProgress)
    }
    var recommendations by remember(titleId) { mutableStateOf<List<CatalogItemDTO>>(emptyList()) }
    val ratings = rememberTitleRatings(titleId, platform)
    val preference = rememberTitlePreferenceState(titleId, data.syncedPref, platform)
    val reviews = rememberTitleReviews(titleId, platform)
    LaunchedEffect(titleId, show) {
        if (show) runCatching { platform.withApi { it.catalog.syncShowSeasons(titleId) } }
    }
    LaunchedEffect(titleId) {
        recommendations = runCatching {
            platform.withApi { it.catalog.listTitleRecommendations(titleId).body().items }
        }.getOrDefault(emptyList())
    }
    val play: (String, String?, String?) -> Unit = { videoId, episodeId, subtitle ->
        platform.play(PlaybackRequest(titleId, episodeId, videoId, name, subtitle))
    }
    val action = titleAction(data.videos, show, data.episodes, nextEpisode, episodeProgress, data.progress, play)
        .orProcessing(data.processing[null].takeUnless { show })
    // Like the other platforms' title page, whether or not the title plays yet. A TV plays the trailer in Quay's
    // own player and has no browser for the YouTube search the others fall back to, so the button waits for one.
    val trailer = rememberTitleTrailer(titleId, platform)
    val openTrailer = trailer?.takeIf { name.isNotBlank() }?.let {
        { launchTrailer(platform, titleId, name, summary?.year, it) }
    }

    // Scrolled back to where it was in the last run; focus follows to the item that had it.
    // Rows by key: the episodes and the titles like it load in later, above and below the row it was at.
    val itemKeys = remember { PageItemKeys() }
    val listState = rememberPageListState(itemKeys)
    // Past the header the artwork only distracts from the episode and recommendation rows, so it dims.
    val scrolled by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 160 }
    }
    val dim by animateFloatAsState(if (scrolled) 0.65f else 0f, label = "backdrop-dim")
    val background = MaterialTheme.colorScheme.background
    Box(modifier.fillMaxSize()) {
        TvBackdrop(
            url = summary?.let {
                tmdbArtworkUrl(it.backdrop, "w1280")
                    ?: tmdbArtworkUrl(it.poster.resolve(language), "w780")
            },
            modifier = Modifier.fillMaxSize(),
        )
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = dim }.background(background))
        TvRowPage(focus, itemKeys, listState) {
            item(key = TITLE_INITIAL_FOCUS) {
                TvTitleHeader(
                    name = name,
                    logoPath = summary?.logo?.resolve(language)?.takeIf { it.isNotBlank() },
                    metadata = listOfNotNull(
                        summary?.year?.toString(),
                        runtimeLabel(data.title?.runtimeMinutes?.takeUnless { show }),
                    ) + data.title?.genres.orEmpty().map { it.resolve(language) }.filter { it.isNotBlank() }.take(3),
                    ratings = ratings,
                    quality = data.quality,
                    overview = data.title?.overview?.resolve(language).orEmpty(),
                    action = action,
                    onOpenTrailer = openTrailer,
                    preference = preference,
                    focus = focus,
                )
            }
            if (show && data.episodes.isNotEmpty()) {
                item(key = "episodes") {
                    TvSeasonEpisodes(titleId, data, nextEpisode, episodeProgress, language, focus, play)
                }
            }
            item(key = "reviews") { TvReviews(reviews, focus) }
            if (recommendations.isNotEmpty()) {
                item(key = "more") {
                    TvShelf(
                        title = quayString(Res.string.title_more_like_this),
                        focus = focus,
                        focusKeys = recommendations.map { "more:${it.kind.value}:${it.tmdbId}" },
                    ) {
                        items(recommendations, key = { "${it.kind.value}:${it.tmdbId}" }) { item ->
                            TvArtworkCard(
                                imageUrl = tmdbArtworkUrl(item.poster, "w342"),
                                title = item.name,
                                subtitle = item.year?.toString(),
                                width = 124.dp,
                                aspectRatio = 2f / 3f,
                                onClick = { openRecommendation(item) },
                                modifier = Modifier.restorableFocus(focus, "more:${item.kind.value}:${item.tmdbId}"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberOpenRecommendation(
    platform: QuayPlatformBridge,
    onOpenTitle: (String) -> Unit,
): (CatalogItemDTO) -> Unit {
    val scope = rememberCoroutineScope()
    return { item ->
        Usage.picked("recommendations")
        scope.launch { importCatalogItem(platform, item)?.let(onOpenTitle) }
    }
}

@Composable
private fun runtimeLabel(minutes: Int?): String? =
    minutes?.takeIf { it > 0 }?.let { quayString(Res.string.title_minutes, it) }

@Suppress("LongParameterList")
@Composable
private fun titleAction(
    videos: List<PlayableVideo>?,
    show: Boolean,
    episodes: List<ShowEpisode>,
    nextEpisode: ShowEpisode?,
    episodeProgress: Map<EpisodeId, WatchProgress>,
    progress: List<WatchProgress>,
    play: (String, String?, String?) -> Unit,
): TitleAction {
    val nextVideoId = nextEpisode?.videoId?.value
    if (show && nextEpisode != null && nextVideoId != null) {
        val code = episodeCode(nextEpisode.seasonNumber, nextEpisode.episodeNumber)
        val row = episodeProgress[nextEpisode.id]
        val verb = quayString(if (row.inProgress()) Res.string.card_resume else Res.string.card_play)
        return TitleAction(
            label = listOfNotNull(verb, code).joinToString(" "),
            progress = row?.takeIf { it.inProgress() }?.fraction(),
            play = { play(nextVideoId, nextEpisode.id.value, code) },
        )
    }
    val movieVideoId = videos?.firstOrNull { it.episodeId == null }?.id?.value
    if (!show && movieVideoId != null) {
        val row = progress.firstOrNull { it.episodeId == null }
        return TitleAction(
            label = quayString(if (row.inProgress()) Res.string.card_resume else Res.string.card_play),
            progress = row?.takeIf { it.inProgress() }?.fraction(),
            play = { play(movieVideoId, null, null) },
        )
    }
    val loading = videos == null || (show && episodes.isEmpty())
    return TitleAction(quayString(if (loading) Res.string.tv_loading else Res.string.tv_not_available_yet), null, null)
}

/** A film on its way says how far it is until it plays, on the button or, while another video plays, below it. */
@Composable
private fun TitleAction.orProcessing(processing: VideoProcessing?): TitleAction {
    if (processing == null) return this
    val line = processingText(processing).line
    if (play != null) return copy(note = line)
    return copy(label = line, progress = processing.progress)
}

@Composable
internal fun TvTitleHeader(
    name: String,
    logoPath: String?,
    metadata: List<String>,
    ratings: TitleRatingsOutputBody?,
    quality: MediaQuality,
    overview: String,
    action: TitleAction,
    onOpenTrailer: (() -> Unit)?,
    preference: TitlePreferenceState,
    focus: TvFocusMemory,
    modifier: Modifier = Modifier,
) {
    // Back up on a button, the whole header shows again, from the logo down, not just the button.
    Column(
        modifier = modifier.tvShowWhole().padding(top = 72.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = TvSafeHorizontal).widthIn(max = 520.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TvTitleLogo(logoPath = logoPath, name = name)
            TitleRatingsRow(
                rottenTomatoes = ratings?.rottenTomatoes,
                ageRating = ratings?.let { ageRatingText(it.minimumAge, it.ageRating) },
                details = metadata.joinToString(" · "),
                textColor = MaterialTheme.colorScheme.onSurface,
                secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant,
                textStyle = MaterialTheme.typography.labelLarge,
                ageStyle = MaterialTheme.typography.labelMedium,
            )
            MediaBadges(
                quality = quality,
                textColor = MaterialTheme.colorScheme.onSurface,
                textStyle = MaterialTheme.typography.labelMedium,
            )
            if (overview.isNotBlank()) {
                Text(
                    overview,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        TvTitleButtons(action, onOpenTrailer, preference, focus)
        action.progress?.let { TvProgressBar(it, Modifier.padding(horizontal = TvSafeHorizontal).width(220.dp)) }
        action.note?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = TvSafeHorizontal),
            )
        }
    }
}

/**
 * The page's buttons: Play, the trailer, and what the profile can set for the title. A row too long for the screen
 * scrolls to the focused one. Coming up from the rows below, focus returns to the button it left, not to whichever
 * happens to be above the card.
 */
@Composable
private fun TvTitleButtons(
    action: TitleAction,
    onOpenTrailer: (() -> Unit)?,
    preference: TitlePreferenceState,
    focus: TvFocusMemory,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = TvSafeHorizontal)
            // Inside the scroll, which is a focus group too and would be what gets remembered.
            .focusRestorer()
            .focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // A button that does nothing still keeps focus on this page while the title loads.
        TvButton(
            onClick = { action.play?.invoke() },
            modifier = Modifier.restorableFocus(focus, TITLE_INITIAL_FOCUS),
            contentPadding = TvButtonWithIconPadding,
        ) {
            if (action.play != null) Icon(Icons.Rounded.PlayArrow, contentDescription = null, Modifier.size(20.dp))
            Text(action.label, Modifier.padding(start = 8.dp))
        }
        onOpenTrailer?.let {
            TvTitleButton(
                Icons.Rounded.PlayArrow,
                quayString(Res.string.title_trailer),
                it,
                Modifier.restorableFocus(focus, "title-trailer"),
            )
        }
        TvPreferenceButton(preference.watchlistButton(), Modifier.restorableFocus(focus, "title-watchlist"))
        TvPreferenceButton(preference.likeButton(), Modifier.restorableFocus(focus, "title-like"))
        TvPreferenceButton(preference.dislikeButton(), Modifier.restorableFocus(focus, "title-dislike"))
        TvPreferenceButton(preference.watchedButton(), Modifier.restorableFocus(focus, "title-watched"))
    }
}

/** A preference's button, filled while it is set, as the open season's is. */
@Composable
private fun TvPreferenceButton(button: TitlePreferenceButton, modifier: Modifier = Modifier) =
    TvTitleButton(button.icon, button.label, button.onClick, modifier, outlined = !button.on)

@Composable
private fun TvTitleButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    outlined: Boolean = true,
) {
    TvButton(onClick, modifier, outlined, TvButtonWithIconPadding) {
        Icon(icon, contentDescription = null, Modifier.size(20.dp))
        Text(label, Modifier.padding(start = 8.dp))
    }
}

@Composable
internal fun TvSeasonEpisodes(
    titleId: String,
    data: TitleScreenData,
    nextEpisode: ShowEpisode?,
    episodeProgress: Map<EpisodeId, WatchProgress>,
    language: String,
    focus: TvFocusMemory,
    play: (String, String?, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val episodes = data.episodes
    val showArtwork = data.title?.summary?.let(::titleArtworkUrl)
    val seasons = remember(episodes) { episodes.groupBy { it.seasonNumber } }
    // The season picked comes back with the page after a restart.
    var selected by rememberPageSeason(titleId)
    val season = selected?.takeIf { it in seasons }
        ?: nextEpisode?.seasonNumber?.takeIf { it in seasons }
        ?: seasons.keys.first()
    val seasonEpisodes = seasons.getValue(season)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (seasons.size > 1) {
            val seasonState = rememberLazyListState()
            val seasonKeys = remember(seasons) { seasons.keys.map { "season:$it" } }
            // A season picked off screen takes focus again after a restart, as an episode does ([TvShelf]).
            ScrollToRestoredFocus(focus, seasonState, seasonKeys)
            // Focusing a season opens it, so the remote enters the row at the open one, not at the nearest.
            val openSeason = remember { FocusRequester() }
            LaunchedEffect(season) {
                val index = seasons.keys.indexOf(season)
                withFrameNanos {}
                if (seasonState.layoutInfo.visibleItemsInfo.none { it.index == index }) seasonState.scrollToItem(index)
            }
            TvLazyRow(
                state = seasonState,
                modifier = Modifier.fillMaxWidth().focusRestorer(openSeason),
                contentPadding = PaddingValues(horizontal = TvSafeHorizontal, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(seasons.keys.toList(), key = { it }) { number ->
                    TvButton(
                        outlined = number != season,
                        // Like a TV tab row, focusing a season shows its episodes.
                        onClick = { selected = number },
                        modifier = Modifier
                            .then(if (number == season) Modifier.focusRequester(openSeason) else Modifier)
                            .restorableFocus(focus, "season:$number")
                            .onFocusChanged { if (it.isFocused) selected = number },
                    ) { Text(quayString(Res.string.title_season, number)) }
                }
            }
        } else {
            Text(
                quayString(Res.string.title_season, season),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = TvSafeHorizontal),
            )
        }
        key(season) {
            val rowState = rememberLazyListState()
            val focusKeys = seasonEpisodes.map { "episode:${it.id.value}" }
            LaunchedEffect(Unit) {
                // An episode that is to take focus again, after a restart, is scrolled to instead ([TvShelf]).
                if (focus.restoreKey in focusKeys) return@LaunchedEffect
                val index = seasonEpisodes.indexOfFirst { it.id == nextEpisode?.id }
                if (index > 0) rowState.scrollToItem(index)
            }
            TvShelf(title = null, state = rowState, focus = focus, focusKeys = focusKeys) {
                items(seasonEpisodes, key = { it.id.value }) { episode ->
                    val processing = data.processing[episode.id.value]
                    TvEpisodeCard(
                        episode,
                        episodeProgress[episode.id],
                        processing,
                        language,
                        focus,
                        play,
                        showArtwork,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvEpisodeCard(
    episode: ShowEpisode,
    progress: WatchProgress?,
    processing: VideoProcessing?,
    language: String,
    focus: TvFocusMemory,
    play: (String, String?, String?) -> Unit,
    showArtwork: String?,
    modifier: Modifier = Modifier,
) {
    val videoId = episode.videoId?.value
    val still = tmdbArtworkUrl(episode.still, "w300")
    val episodeName = episode.name.resolve(language).ifBlank {
        quayString(Res.string.title_episode, episode.episodeNumber)
    }
    val processingLine = processing?.let { processingText(it).line }
    val subtitle = when {
        processingLine != null -> processingLine

        videoId == null -> episodeReleaseLabel(episode.airDate, playable = false)
            ?: quayString(Res.string.tv_not_available)

        progress?.watched == true -> quayString(Res.string.title_watched)

        else -> runtimeLabel(episode.runtimeMinutes)
    }
    TvArtworkCard(
        imageUrl = still ?: showArtwork,
        title = "${episode.episodeNumber}. $episodeName",
        subtitle = subtitle,
        progress = processing?.progress?.takeIf { videoId == null } ?: progress?.takeIf { it.inProgress() }?.fraction(),
        dimmed = videoId == null || (still == null && showArtwork != null),
        width = 236.dp,
        aspectRatio = 16f / 9f,
        onClick = {
            if (videoId != null) {
                play(videoId, episode.id.value, episodeCode(episode.seasonNumber, episode.episodeNumber))
            }
        },
        modifier = modifier.restorableFocus(focus, "episode:${episode.id.value}"),
    )
}
