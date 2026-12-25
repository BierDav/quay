package quay.ui.tv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.data.db.WatchProgress
import quay.data.model.EpisodeId
import quay.data.model.MediaQuality
import quay.data.model.PlayableVideo
import quay.data.model.ShowEpisode
import quay.data.model.TitleKind
import quay.data.model.VideoProcessing
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.title_trailer
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.restore.rememberPageListState
import quay.ui.shared.restore.rememberPageSeason
import quay.ui.shared.screens.MediaBadges
import quay.ui.shared.screens.TitleScreenData
import quay.ui.shared.screens.contentLanguage
import quay.ui.shared.screens.episodeCode
import quay.ui.shared.screens.episodeReleaseLabel
import quay.ui.shared.screens.importCatalogItem
import quay.ui.shared.screens.launchTrailer
import quay.ui.shared.screens.processingText
import quay.ui.shared.screens.rememberTitleReviews
import quay.ui.shared.screens.rememberTitleScreenData
import quay.ui.shared.screens.rememberTitleTrailer
import quay.ui.shared.screens.resolveNextEpisode
import quay.ui.shared.titleArtworkUrl
import quay.ui.shared.tmdbArtworkUrl
import quay.ui.shared.tv.tvShowWhole

internal const val TITLE_INITIAL_FOCUS = "title-play"

/**
 * The main button of a title page: what it says, how far along it is, and what it plays; [note] says what else is
 * going on, such as a replacement video still processing.
 */
private data class TitleAction(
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
    val scope = rememberCoroutineScope()
    val summary = data.title?.summary
    val name = summary?.let { it.name.resolve(language, it.originalTitle) }.orEmpty()
    val show = summary?.kind == TitleKind.SHOW
    val episodeProgress = remember(data.progress) {
        data.progress.mapNotNull { row -> row.episodeId?.let { it to row } }.toMap()
    }
    val nextEpisode = remember(data.episodes, episodeProgress) {
        resolveNextEpisode(data.episodes, episodeProgress)
    }
    var recommendations by remember(titleId) { mutableStateOf<List<CatalogItemDTO>>(emptyList()) }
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
    val listState = rememberPageListState()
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
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = TvSafeVertical),
        ) {
            item(key = "header") {
                TvTitleHeader(
                    name = name,
                    logoPath = summary?.logo?.resolve(language)?.takeIf { it.isNotBlank() },
                    metadata = listOfNotNull(
                        summary?.year?.toString(),
                        data.title?.runtimeMinutes?.takeIf { !show && it > 0 }?.let { "$it min" },
                    ) + data.title?.genres.orEmpty().map { it.resolve(language) }.filter { it.isNotBlank() }.take(3),
                    quality = data.quality,
                    overview = data.title?.overview?.resolve(language).orEmpty(),
                    action = action,
                    onOpenTrailer = openTrailer,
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
                        title = "More like this",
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
                                onClick = { scope.launch { importCatalogItem(platform, item)?.let(onOpenTitle) } },
                                modifier = Modifier.restorableFocus(focus, "more:${item.kind.value}:${item.tmdbId}"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Suppress("LongParameterList")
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
        val verb = if (row.inProgress()) "Resume" else "Play"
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
            label = if (row.inProgress()) "Resume" else "Play",
            progress = row?.takeIf { it.inProgress() }?.fraction(),
            play = { play(movieVideoId, null, null) },
        )
    }
    val loading = videos == null || (show && episodes.isEmpty())
    return TitleAction(if (loading) "Loading…" else "Not available yet", null, null)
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
private fun TvTitleHeader(
    name: String,
    logoPath: String?,
    metadata: List<String>,
    quality: MediaQuality,
    overview: String,
    action: TitleAction,
    onOpenTrailer: (() -> Unit)?,
    focus: TvFocusMemory,
    modifier: Modifier = Modifier,
) {
    // Back up on the button, the whole header shows again, from the logo down, not just the button.
    Column(
        modifier = modifier
            .tvShowWhole()
            .padding(start = TvSafeHorizontal, end = TvSafeHorizontal, top = 72.dp)
            .widthIn(max = 520.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TvTitleLogo(logoPath = logoPath, name = name)
        if (metadata.isNotEmpty()) {
            Text(
                metadata.joinToString(" · "),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        MediaBadges(
            quality = quality,
            textColor = MaterialTheme.colorScheme.onSurface,
            textStyle = MaterialTheme.typography.labelMedium,
        )
        if (overview.isNotBlank()) {
            Text(overview, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        Row(
            modifier = Modifier.focusRestorer().focusGroup(),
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
                TvButton(
                    onClick = it,
                    outlined = true,
                    modifier = Modifier.restorableFocus(focus, "title-trailer"),
                    contentPadding = TvButtonWithIconPadding,
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, Modifier.size(20.dp))
                    Text(quayString(Res.string.title_trailer), Modifier.padding(start = 8.dp))
                }
            }
        }
        action.progress?.let { TvProgressBar(it, Modifier.width(220.dp)) }
        action.note?.let {
            Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun TvSeasonEpisodes(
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
            LazyRow(
                state = seasonState,
                modifier = Modifier.fillMaxWidth().focusRestorer(),
                contentPadding = PaddingValues(horizontal = TvSafeHorizontal, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(seasons.keys.toList(), key = { it }) { number ->
                    TvButton(
                        outlined = number != season,
                        // Like a TV tab row, focusing a season shows its episodes.
                        onClick = { selected = number },
                        modifier = Modifier
                            .restorableFocus(focus, "season:$number")
                            .onFocusChanged { if (it.isFocused) selected = number },
                    ) { Text("Season $number") }
                }
            }
        } else {
            Text(
                "Season $season",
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
    val episodeName = episode.name.resolve(language).ifBlank { "Episode ${episode.episodeNumber}" }
    val processingLine = processing?.let { processingText(it).line }
    val subtitle = when {
        processingLine != null -> processingLine
        videoId == null -> episodeReleaseLabel(episode.airDate, playable = false) ?: "Not available"
        progress?.watched == true -> "Watched"
        else -> episode.runtimeMinutes?.let { "$it min" }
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
