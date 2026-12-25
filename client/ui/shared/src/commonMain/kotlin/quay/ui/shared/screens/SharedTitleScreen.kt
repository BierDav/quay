package quay.ui.shared.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RemoveDone
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.TitleRatingsOutputBody
import quay.api.generated.models.TitleTrailerOutputBody
import quay.data.db.TitlePreferenceEntity
import quay.data.db.WatchProgress
import quay.data.download.DownloadOrder
import quay.data.model.EpisodeId
import quay.data.model.EpisodeProgressRef
import quay.data.model.EpisodeRef
import quay.data.model.MediaQuality
import quay.data.model.PlayableVideo
import quay.data.model.ShowEpisode
import quay.data.model.StoredVideo
import quay.data.model.TitleDetail
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.model.VideoId
import quay.data.model.VideoProcessing
import quay.data.model.latestBySlot
import quay.data.model.resolvePlayablePivot
import quay.data.model.toVideoProcessing
import quay.data.repository.LibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.action_back
import quay.ui.resources.card_mark_unwatched
import quay.ui.resources.card_mark_watched
import quay.ui.resources.card_play
import quay.ui.resources.card_play_from_start
import quay.ui.resources.card_resume
import quay.ui.resources.downloads_done
import quay.ui.resources.downloads_in_progress
import quay.ui.resources.hero_episode_code
import quay.ui.resources.title_choose_season
import quay.ui.resources.title_continue_watching
import quay.ui.resources.title_dislike
import quay.ui.resources.title_disliked
import quay.ui.resources.title_download
import quay.ui.resources.title_download_episode
import quay.ui.resources.title_downloads_on
import quay.ui.resources.title_episode
import quay.ui.resources.title_genres
import quay.ui.resources.title_keep_next
import quay.ui.resources.title_less
import quay.ui.resources.title_like
import quay.ui.resources.title_liked
import quay.ui.resources.title_minutes
import quay.ui.resources.title_more
import quay.ui.resources.title_more_like_this
import quay.ui.resources.title_no_video
import quay.ui.resources.title_original_title
import quay.ui.resources.title_release_year
import quay.ui.resources.title_runtime
import quay.ui.resources.title_season
import quay.ui.resources.title_seasons
import quay.ui.resources.title_seasons_one
import quay.ui.resources.title_status
import quay.ui.resources.title_trailer
import quay.ui.resources.title_watch_now
import quay.ui.resources.title_watched
import quay.ui.resources.title_watchlist
import quay.ui.resources.title_watchlisted
import quay.ui.shared.ArtworkImage
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.ReportTitleSeed
import quay.ui.shared.TitleArtwork
import quay.ui.shared.connect.QuayConnect
import quay.ui.shared.gutters
import quay.ui.shared.pagePadding
import quay.ui.shared.pageSides
import quay.ui.shared.restore.rememberPageListState
import quay.ui.shared.restore.rememberPageSeason
import quay.ui.shared.titleArtworkUrl
import quay.ui.shared.tmdbArtworkUrl
import quay.ui.shared.tmdbLogoUrl
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.TvLayer
import quay.ui.shared.tv.TvRingFrame
import quay.ui.shared.tv.pageFocusRoom
import quay.ui.shared.tv.tvInitialFocus
import quay.ui.shared.tv.tvMenuItem
import quay.ui.shared.tv.tvPageTop
import quay.ui.shared.tv.tvRememberFocus
import quay.ui.shared.tv.tvRingAround
import quay.ui.shared.tv.tvRingFrame
import quay.ui.shared.tv.tvRingShape
import quay.ui.shared.tv.tvRow
import quay.ui.shared.tv.tvSnapScroll

/** How many episodes, from the one playing on, a show with keep next on keeps downloaded. */
internal const val SMART_DOWNLOAD_WINDOW = 5

/**
 * Everything a title page shows from the local database: details, videos, episodes, progress, preferences, and the
 * videos still on their way ([processing], by episode id, or null for the film).
 */
data class TitleScreenData(
    val title: TitleDetail?,
    val videos: List<PlayableVideo>?,
    val episodes: List<ShowEpisode>,
    val progress: List<WatchProgress>,
    val syncedPref: TitlePreferenceEntity?,
    val processing: Map<String?, VideoProcessing> = emptyMap(),
    val quality: MediaQuality = MediaQuality(),
    val stored: List<StoredVideo> = emptyList(),
)

/** The current profile's connection for online-only library updates. */
val LocalLibraryConnect = staticCompositionLocalOf<QuayConnect?> { null }

/** Observes [TitleScreenData] for [titleId]. */
@Composable
fun rememberTitleScreenData(titleId: String, store: ProfileSyncStore, library: LibraryRepository): TitleScreenData {
    val title by remember(library, titleId) { library.watchTitle(TitleId(titleId)) }
        .collectAsStateWithLifecycle(initialValue = null)
    val readyVideos by remember(store, titleId) {
        store.session.database.watch { titles().watchPlayableVideos(TitleId(titleId)) }
    }.collectAsStateWithLifecycle(initialValue = null)
    val readyEpisodes by remember(store, titleId) {
        store.session.database.watch { titles().watchEpisodes(TitleId(titleId)) }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val progress by remember(store, titleId) {
        store.session.database.watch { progress().watchTitle(store.profileId, TitleId(titleId)) }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val syncedPref by remember(store, titleId) {
        store.session.database.watch { preferences().ofTitle(store.profileId, TitleId(titleId)) }
    }.collectAsStateWithLifecycle(initialValue = null)
    val stored by remember(store, titleId) {
        store.session.database.watch { titles().storedVideos(TitleId(titleId)) }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val quality = remember(stored) {
        MediaQuality.of(stored.mapNotNull { it.picture }, stored.flatMap { it.audio })
    }
    val connect = LocalLibraryConnect.current
    val liveState = connect?.processing?.collectAsStateWithLifecycle()?.value.orEmpty()
    val slots = remember(liveState, titleId) { liveState.filter { it.titleId == titleId }.latestBySlot() }
    val processing = remember(slots) { slots.mapValues { (_, row) -> row.toVideoProcessing() } }
    val episodes = remember(readyEpisodes, slots, processing) {
        readyEpisodes.map { episode ->
            val live = slots[episode.id.value]
            if (episode.videoId == null && live != null && processing[episode.id.value]?.playable == true) {
                episode.copy(videoId = VideoId(live.id), live = true)
            } else {
                episode
            }
        }
    }
    val videos = remember(readyVideos, episodes, slots, processing) {
        readyVideos?.let { ready ->
            val film = slots[null]?.takeIf {
                processing[null]?.playable == true && ready.none { it.episodeId == null }
            }
            ready + listOfNotNull(film?.let { PlayableVideo(VideoId(it.id), null, null, null, null, live = true) }) +
                episodes.filter { it.live }.mapNotNull { episode ->
                    episode.videoId?.let { id ->
                        PlayableVideo(
                            id,
                            episode.id,
                            episode.seasonNumber,
                            episode.episodeNumber,
                            episode.name,
                            live = true,
                        )
                    }
                }
        }
    }
    return TitleScreenData(title, videos, episodes, progress, syncedPref, processing, quality, stored)
}

/**
 * The episode Watch now plays: the next unwatched or in-progress one, or the latest available episode once the
 * profile has caught up.
 */
fun resolveNextEpisode(episodes: List<ShowEpisode>, episodeProgress: Map<EpisodeId, WatchProgress>): ShowEpisode? {
    val refs = episodes.map { it.ref() }
    val progressRefs = episodeProgress.entries.associate { (episodeId, row) ->
        episodeId.value to
            EpisodeProgressRef(episodeId.value, row.watched, row.positionSeconds, row.updatedAt.toString())
    }
    // Caught up with nothing new to play: offer the latest available episode again.
    val pivot = resolvePlayablePivot(refs, progressRefs) ?: refs.lastOrNull { it.videoId != null }
    return episodes.firstOrNull { it.id.value == pivot?.episodeId }
}

/** "S01E02" for a season and episode number, or null when either is unknown. */
fun episodeCode(season: Int?, episode: Int?): String? {
    if (season == null || episode == null) return null
    return "S" + season.toString().padStart(2, '0') + "E" + episode.toString().padStart(2, '0')
}

/** Downloads of one title: the movie file, or a show's episodes one by one and its keep-next window. */
private class TitleDownloads(
    private val titleId: String,
    private val name: String,
    private val episodes: List<ShowEpisode>,
    private val movieVideoId: String?,
    private val episodeProgress: Map<EpisodeId, WatchProgress>,
    private val downloads: Map<String, Float>,
    private val tracked: Boolean,
    private val onTrackedChange: (Boolean) -> Unit,
    private val platform: QuayPlatformBridge,
) {
    // A video still being made plays, but has nothing to download until it is ready.
    val videoIds: List<String> = if (episodes.isNotEmpty()) {
        episodes.mapNotNull {
            it.videoId?.value.takeUnless { _ -> it.live }
        }
    } else {
        listOfNotNull(movieVideoId)
    }
    val active: Map<String, Float> = videoIds.mapNotNull { id -> downloads[id]?.let { id to it } }.toMap()

    /** On while anything is on disk, or while a show keeps its next episodes (even with nothing left). */
    val enabled get() = active.isNotEmpty() || tracked
    val overallProgress: Float? = active.values.takeIf { it.isNotEmpty() }?.average()?.toFloat()

    /** Downloads the film, or deletes its download. */
    fun toggleMovie() {
        val videoId = movieVideoId ?: return
        if (videoId in active) {
            platform.removeDownload(videoId)
        } else {
            platform.enqueueDownload(videoId, name, DownloadOrder(titleId))
        }
    }

    /**
     * Turns keep next on, downloading the next unwatched episodes from [pivotEpisodeId], or off, which stops the
     * show's downloads and deletes them.
     */
    fun setKeepNext(on: Boolean, pivotEpisodeId: String?) {
        platform.setSeriesTracked(titleId, on)
        onTrackedChange(on)
        if (!on) {
            active.keys.forEach(platform::removeDownload)
            return
        }
        val sorted = episodes.map { it.downloadRef() }.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
        val start = sorted.indexOfFirst { it.episodeId == pivotEpisodeId }.coerceAtLeast(0)
        sorted.drop(start)
            .filter { it.videoId != null && episodeProgress[EpisodeId(it.episodeId)]?.watched != true }
            .take(SMART_DOWNLOAD_WINDOW)
            .forEach { ep ->
                ep.videoId?.let {
                    platform.enqueueDownload(it, episodeDownloadLabel(name, ep), episodeDownloadOrder(titleId, ep))
                }
            }
    }

    fun toggleEpisode(episodeId: String) {
        val episode = episodes.firstOrNull { it.id.value == episodeId } ?: return
        val videoId = episode.videoId?.value?.takeUnless { episode.live } ?: return
        if (downloads[videoId] != null) {
            platform.removeDownload(videoId)
        } else {
            val ref = episode.ref()
            platform.enqueueDownload(videoId, episodeDownloadLabel(name, ref), episodeDownloadOrder(titleId, ref))
        }
    }
}

@Suppress("CyclomaticComplexMethod", "LongMethod")
@Composable
fun SharedTitleScreen(
    titleId: String,
    summary: TitleSummary?,
    store: ProfileSyncStore,
    library: LibraryRepository,
    platform: QuayPlatformBridge,
    onOpenTitle: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val data = rememberTitleScreenData(titleId, store, library)
    val (title, videos, episodes, progress, syncedPref) = data
    val processing = data.processing
    val language = contentLanguage()
    val scope = rememberCoroutineScope()
    val downloadStates by platform.downloads.collectAsStateWithLifecycle()
    val allDownloads = remember(downloadStates) { downloadStates.mapValues { it.value.progress } }
    val episodeProgress = remember(progress) {
        progress.mapNotNull { row -> row.episodeId?.let { it to row } }.toMap()
    }
    val hasInProgress = remember(progress) { progress.any { it.positionSeconds > 0.0 && !it.watched } }
    val artwork = title?.summary ?: summary
    val name = artwork?.let { it.name.resolve(language, it.originalTitle) }.orEmpty()
    val movieVideo = remember(videos) { videos?.firstOrNull { it.episodeId == null } }
    val movieVideoId = movieVideo?.id?.value
    val nextEpisode = remember(episodes, episodeProgress) { resolveNextEpisode(episodes, episodeProgress) }
    var tracked by remember(titleId) { mutableStateOf(platform.isSeriesTracked(titleId)) }
    val downloads = TitleDownloads(
        titleId = titleId,
        name = name,
        episodes = episodes,
        movieVideoId = movieVideo?.takeUnless { it.live }?.id?.value,
        episodeProgress = episodeProgress,
        downloads = allDownloads,
        tracked = tracked,
        onTrackedChange = { tracked = it },
        platform = platform,
    )
    LaunchedEffect(platform) { platform.refreshDownloads() }
    var seasonsSyncing by remember(titleId) { mutableStateOf(true) }
    LaunchedEffect(titleId, artwork?.kind) {
        if (artwork?.kind == TitleKind.SHOW) {
            runCatching { platform.withApi { it.catalog.syncShowSeasons(titleId) } }
            seasonsSyncing = false
        }
    }
    var recommendations by remember(titleId) { mutableStateOf<List<CatalogItemDTO>>(emptyList()) }
    var recommendationsLoading by remember(titleId) { mutableStateOf(true) }
    val recommendationsLang = tmdbLanguageTag()
    val ratings = rememberTitleRatings(titleId, platform)
    val reviews = rememberTitleReviews(titleId, platform)
    LaunchedEffect(titleId, recommendationsLang) {
        recommendations = runCatching {
            platform.withApi { it.catalog.listTitleRecommendations(titleId, lang = recommendationsLang).body().items }
        }.getOrDefault(emptyList())
        recommendationsLoading = false
    }
    val logoPath = artwork?.logo?.resolve(language)?.takeIf { it.isNotBlank() }
    fun play(videoId: String, episodeId: String?, subtitle: String?, fromStart: Boolean = false) {
        episodeId?.let { scope.launch { keepNextFrom(platform, store, titleId, it, name) } }
        val start = if (fromStart) 0.0 else null
        platform.play(PlaybackRequest(titleId, episodeId, videoId, name, subtitle, startPositionSeconds = start))
    }

    val nextVideoId = nextEpisode?.videoId?.value
    val watchNow: Pair<String, () -> Unit>? = when {
        nextEpisode != null && nextVideoId != null -> {
            val code = episodeCode(nextEpisode.seasonNumber, nextEpisode.episodeNumber)
            // Written the way the home hero writes it, "S1 · E2".
            val label = quayString(
                Res.string.hero_episode_code,
                nextEpisode.seasonNumber,
                nextEpisode.episodeNumber,
            )
            label to { play(nextVideoId, nextEpisode.id.value, code) }
        }

        movieVideoId != null -> "Quay" to { play(movieVideoId, null, null) }

        else -> null
    }
    val trailer = rememberTitleTrailer(titleId, platform)
    val openTrailer: (() -> Unit)? = name.takeIf { it.isNotBlank() }?.let {
        { launchTrailer(platform, titleId, name, artwork?.year, trailer) }
    }

    val seasonCount = remember(episodes) { episodes.map { it.seasonNumber }.distinct().size }
    val summaryHeader: @Composable (Boolean) -> Unit = { wide ->
        TitleSummaryHeader(
            name = name,
            logoPath = logoPath,
            metadata = listOfNotNull(
                artwork?.year?.toString(),
                titleLength(artwork?.kind, title?.runtimeMinutes, seasonCount),
            ),
            rottenTomatoes = ratings?.rottenTomatoes,
            ageRating = ratings?.let { ageRatingText(it.minimumAge, it.ageRating) },
            quality = data.quality,
            overview = title?.overview?.resolve(language).orEmpty(),
            watchNowLabel = quayString(
                if (hasInProgress) Res.string.title_continue_watching else Res.string.title_watch_now,
            ),
            watchNow = watchNow,
            processing = processing[null].takeIf { artwork?.kind == TitleKind.MOVIE },
            watchlisted = syncedPref?.watchlisted == true,
            watched = syncedPref?.watched == true,
            rating = syncedPref?.rating?.toInt(),
            downloadAvailable = platform.supportsDownloads && (downloads.videoIds.isNotEmpty() || downloads.enabled),
            downloadEnabled = downloads.enabled,
            downloadProgress = downloads.overallProgress,
            keepNext = tracked.takeIf { artwork?.kind == TitleKind.SHOW },
            wide = wide,
            onOpenTrailer = openTrailer,
            onToggleDownload = {
                if (artwork?.kind == TitleKind.SHOW) {
                    downloads.setKeepNext(!tracked, nextEpisode?.id?.value)
                } else {
                    downloads.toggleMovie()
                }
            },
            onUpdatePreference = { wl, wd, rt ->
                scope.launch { saveTitlePreference(platform, titleId, wl, wd, rt) }
            },
        )
    }

    // This page, and the navigation bar while it is on top, take their colours from the title's artwork.
    ReportTitleSeed(titleId, artwork?.let(::titleArtworkUrl))
    ProvideTitleActions(store, platform, onOpenTitle) {
        Surface(
            modifier = modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            // The backdrop runs under the rail and the system bars; text and controls stay clear of them.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val page = pagePadding()
                val direction = LocalLayoutDirection.current
                val wide =
                    maxWidth - page.calculateStartPadding(direction) - page.calculateEndPadding(direction) >= 840.dp
                val listState = rememberPageListState()
                val hazeState = rememberHazeState()
                val tv = LocalTvMode.current
                val content = remember { FocusRequester() }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize()
                        .then(
                            if (tv) Modifier.focusRequester(content).focusGroup() else Modifier.hazeSource(hazeState),
                        )
                        .tvSnapScroll(listState, Orientation.Vertical, pageFocusRoom(StickyHeaderHeight)),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = page.calculateBottomPadding()),
                ) {
                    item {
                        TitleHero(
                            artwork,
                            name = name,
                            logoPath = logoPath,
                            onOpenTrailer = openTrailer.takeUnless { wide },
                            summary = if (wide) ({ summaryHeader(true) }) else null,
                        )
                    }
                    if (!wide) {
                        item { Box(Modifier.padding(pageSides())) { summaryHeader(false) } }
                    }
                    when {
                        artwork?.kind == TitleKind.SHOW && episodes.isEmpty() && seasonsSyncing -> item {
                            SkeletonShelf(
                                cardWidth = 220.dp,
                                aspectRatio = 16f / 9f,
                                horizontalPadding = 20.dp,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }

                        artwork?.kind == TitleKind.SHOW -> item {
                            SeasonEpisodes(
                                show = artwork,
                                episodes = episodes,
                                nextEpisode = nextEpisode,
                                episodeProgress = episodeProgress,
                                processing = processing,
                                downloads = allDownloads,
                                language = language,
                                onDownloadEpisode = if (platform.supportsDownloads) downloads::toggleEpisode else null,
                                play = ::play,
                            )
                        }

                        videos == null -> item { Spacer(Modifier.height(20.dp)) }

                        videos.isEmpty() && processing[null] == null -> item {
                            Text(
                                quayString(Res.string.title_no_video),
                                modifier = Modifier.fillMaxWidth().padding(pageSides()).padding(20.dp),
                                textAlign = if (wide) TextAlign.Start else TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    item { TitleReviewsSection(reviews, Modifier.padding(vertical = 8.dp)) }
                    if (recommendationsLoading) {
                        item {
                            SkeletonShelf(
                                cardWidth = 128.dp,
                                aspectRatio = 2f / 3f,
                                horizontalPadding = 20.dp,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                    } else if (recommendations.isNotEmpty()) {
                        item {
                            CatalogShelf(
                                title = quayString(Res.string.title_more_like_this),
                                items = recommendations,
                                posterWidth = 128.dp,
                                horizontalPadding = 20.dp,
                                onSelect = { item ->
                                    scope.launch { importCatalogItem(platform, item)?.let(onOpenTitle) }
                                },
                                modifier = Modifier.padding(vertical = 8.dp),
                                remembersCard = true,
                            )
                        }
                    }
                    item {
                        TitleDetails(
                            facts = TitleFacts(
                                originalTitle = artwork?.originalTitle,
                                year = artwork?.year,
                                runtimeMinutes = title?.runtimeMinutes,
                                status = title?.status,
                                genres = title?.genres.orEmpty()
                                    .map { it.resolve(language) }
                                    .filter { it.isNotBlank() },
                            ),
                            stored = data.stored,
                            modifier = Modifier.padding(pageSides()),
                        )
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
                OpenReview(reviews, onOpenOriginal = platform::openExternalUrl)
                TitleStickyHeader(
                    name = name,
                    logoPath = logoPath,
                    listState = listState,
                    hazeState = hazeState,
                    // A TV stops wherever its focused item shows, and with the title beside the rail that can leave the
                    // back button on top of it: there the header comes before the trailer button reaches it.
                    collapseAfter = if (wide && tv) 40.dp else 360.dp,
                )
                val backRing = remember { TvRingFrame() }
                Surface(
                    modifier = Modifier.align(Alignment.TopStart)
                        .padding(start = page.calculateStartPadding(direction), top = page.calculateTopPadding())
                        .padding(16.dp)
                        .tvRingFrame(backRing),
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    shape = CircleShape,
                ) {
                    IconButton(
                        onClick = onBack,
                        // It lies over the page, where a remote finds nothing below it: Down goes to the first item.
                        modifier = Modifier.tvRow().tvRememberFocus().tvRingAround(backRing)
                            .focusProperties { if (tv) down = content }
                            .tvPageTop(under = listState),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, quayString(Res.string.action_back))
                    }
                }
            }
        }
    }
}

/** The title's Rotten Tomatoes score and age rating, once the server answered; null while loading or failed. */
@Composable
private fun rememberTitleRatings(titleId: String, platform: QuayPlatformBridge): TitleRatingsOutputBody? {
    var ratings by remember(titleId) { mutableStateOf<TitleRatingsOutputBody?>(null) }
    val language = tmdbLanguageTag()
    LaunchedEffect(titleId, language) {
        ratings = runCatching {
            platform.withApi { it.catalog.getTitleRatings(titleId, lang = language).body() }
        }.getOrNull()
    }
    return ratings
}

/** How long a title is: a movie's runtime ("2 h 14 min"), a show's number of seasons ("3 seasons"). */
@Composable
private fun titleLength(kind: TitleKind?, runtimeMinutes: Int?, seasons: Int): String? = when {
    kind == TitleKind.SHOW && seasons == 1 -> quayString(Res.string.title_seasons_one)
    kind == TitleKind.SHOW && seasons > 1 -> quayString(Res.string.title_seasons, seasons)
    kind == TitleKind.MOVIE && runtimeMinutes != null && runtimeMinutes > 0 -> formatDuration(runtimeMinutes)
    else -> null
}

/** The title's YouTube trailer as TMDB names it, once the server found one; null while loading or when none. */
@Composable
fun rememberTitleTrailer(titleId: String, platform: QuayPlatformBridge): TitleTrailerOutputBody? {
    var trailer by remember(titleId) { mutableStateOf<TitleTrailerOutputBody?>(null) }
    val language = tmdbLanguageTag()
    LaunchedEffect(titleId, language) {
        trailer = runCatching {
            platform.withApi { api ->
                val response = api.catalog.getTitleTrailer(titleId, language)
                if (response.success) response.body() else null
            }
        }.getOrNull()
    }
    return trailer
}

/**
 * Plays [trailer] in Quay's own player where the platform streams YouTube itself, opens it on YouTube where it
 * cannot, and searches YouTube for the title's trailer when the server knows none.
 */
fun launchTrailer(
    platform: QuayPlatformBridge,
    titleId: String,
    name: String,
    year: Int?,
    trailer: TitleTrailerOutputBody?,
) {
    when {
        trailer != null && platform.playsTrailers -> platform.play(
            PlaybackRequest(titleId, null, trailer.youtubeId, name, trailer.name, trailer = true),
        )

        trailer != null -> platform.openExternalUrl("https://www.youtube.com/watch?v=" + trailer.youtubeId)

        else -> {
            val query = listOfNotNull(name, year?.toString(), "trailer").joinToString(" ")
            platform.openExternalUrl("https://www.youtube.com/results?search_query=" + encodeQueryComponent(query))
        }
    }
}

/** Percent-encodes a URL query component (RFC 3986 unreserved characters pass through). */
internal fun encodeQueryComponent(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val c = byte.toInt() and 0xFF
        val ch = c.toChar()
        if ((ch.isLetterOrDigit() && c < 0x80) || ch in "-._~") {
            append(ch)
        } else {
            append('%')
            append("0123456789ABCDEF"[c shr 4])
            append("0123456789ABCDEF"[c and 0x0F])
        }
    }
}

internal const val TITLE_HERO_TAG = "title-hero"

@Composable
private fun TitleHero(
    artwork: TitleSummary?,
    name: String,
    logoPath: String?,
    onOpenTrailer: (() -> Unit)?,
    summary: (@Composable () -> Unit)?,
) {
    val wide = summary != null
    val background = MaterialTheme.colorScheme.background
    val scrim = if (wide) HeroScrim.WIDE else HeroScrim.NARROW
    val page = pagePadding()
    val direction = LocalLayoutDirection.current
    val pageStart = page.calculateStartPadding(direction)
    val pageEnd = page.calculateEndPadding(direction)
    BoxWithConstraints(
        Modifier.fillMaxWidth().heightIn(min = if (wide) 560.dp else 480.dp).testTag(TITLE_HERO_TAG).tvPageTop(),
    ) {
        artwork?.let { TitleArtwork(it, Modifier.matchParentSize().heroScrim(scrim, background)) }
        if (summary != null) {
            Box(
                Modifier.align(Alignment.BottomStart)
                    .padding(start = pageStart, top = 120.dp, bottom = 24.dp)
                    .widthIn(max = minOf(560.dp, (maxWidth - pageStart - pageEnd) * 0.58f))
                    .fillMaxWidth(),
            ) {
                summary()
            }
        } else if (name.isNotBlank() || onOpenTrailer != null) {
            // On narrow layouts the trailer and the logo sit low on the artwork, the summary below it.
            Column(
                Modifier.align(Alignment.BottomCenter)
                    .padding(start = pageStart + 24.dp, end = pageEnd + 24.dp, bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                onOpenTrailer?.let { TrailerButton(it) }
                if (name.isNotBlank()) TitleLogo(name = name, logoPath = logoPath, large = false, centered = true)
            }
        }
    }
}

@Composable
private fun TrailerButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    HeroPillButton(quayString(Res.string.title_trailer), Icons.Rounded.PlayArrow, onClick, modifier.tvRow())
}

@Suppress("LongParameterList")
@Composable
private fun TitleSummaryHeader(
    name: String,
    logoPath: String?,
    metadata: List<String>,
    rottenTomatoes: Int?,
    ageRating: String?,
    quality: MediaQuality,
    overview: String,
    watchNowLabel: String,
    watchNow: Pair<String, () -> Unit>?,
    processing: VideoProcessing?,
    watchlisted: Boolean,
    watched: Boolean,
    rating: Int?,
    downloadAvailable: Boolean,
    downloadEnabled: Boolean,
    downloadProgress: Float?,
    /** For a show, whether it keeps its next episodes downloaded; null for a film. */
    keepNext: Boolean?,
    wide: Boolean,
    onOpenTrailer: (() -> Unit)?,
    onToggleDownload: () -> Unit,
    onUpdatePreference: (Boolean, Boolean, Int?) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val alignment = if (wide) Alignment.Start else Alignment.CenterHorizontally
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        horizontalAlignment = alignment,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // On narrow layouts the trailer and the logo already sit on the artwork above.
        if (wide) {
            onOpenTrailer?.let { TrailerButton(it, Modifier.padding(bottom = 6.dp)) }
            TitleLogo(name = name, logoPath = logoPath, large = true, centered = false)
        }
        TitleRatingsRow(
            rottenTomatoes = rottenTomatoes,
            ageRating = ageRating,
            details = metadata.joinToString(" · "),
            textColor = MaterialTheme.colorScheme.onSurface,
            secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant,
            arrangement = Arrangement.spacedBy(10.dp, alignment),
        )
        MediaBadges(
            quality = quality,
            textColor = MaterialTheme.colorScheme.onSurface,
            alignment = alignment,
        )
        if (overview.isNotBlank()) {
            val expandable = overview.length > 140
            val interactionSource = remember { MutableInteractionSource() }
            Column(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(top = 6.dp)
                    .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
                    .tvRingShape(12.dp, TextRingPadding)
                    .clickable(enabled = expandable, interactionSource = interactionSource, indication = null) {
                        expanded = !expanded
                    },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    overview,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (expandable) {
                    Text(
                        text = quayString(if (expanded) Res.string.title_less else Res.string.title_more),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
        }
        val firstAction = remember { FocusRequester() }
        TitlePlaybackActions(watchNow, watchNowLabel, firstAction)
        processing?.let {
            TitleProcessingPanel(it, Modifier.widthIn(max = 400.dp).fillMaxWidth().padding(top = 8.dp))
        }
        ActionIconRow(
            first = firstAction,
            watchlisted = watchlisted,
            watched = watched,
            rating = rating,
            downloadAvailable = downloadAvailable,
            downloadEnabled = downloadEnabled,
            downloadProgress = downloadProgress,
            keepNext = keepNext,
            onToggleDownload = onToggleDownload,
            onUpdate = onUpdatePreference,
            arrangement = if (wide) Arrangement.spacedBy(16.dp) else Arrangement.SpaceEvenly,
        )
    }
}

@Composable
private fun TitlePlaybackActions(watchNow: Pair<String, () -> Unit>?, label: String, below: FocusRequester) {
    val (subtitle, onClick) = watchNow ?: return
    val tv = LocalTvMode.current
    WatchNowPill(
        label,
        subtitle,
        onClick,
        Modifier.widthIn(max = 400.dp).fillMaxWidth().padding(top = 8.dp).testTag(TITLE_WATCH_TAG)
            // A TV remote lands here when the page opens. Down leads to the first of the actions below, not to the one
            // that happens to be under the button's middle.
            .tvInitialFocus()
            .focusProperties { if (tv) down = below },
    )
}

internal const val TITLE_WATCH_TAG = "title-watch"

@Composable
private fun downloadActionLabel(enabled: Boolean, complete: Boolean, inProgress: Boolean): String = quayString(
    when {
        complete -> Res.string.downloads_done
        inProgress -> Res.string.downloads_in_progress
        enabled -> Res.string.title_downloads_on
        else -> Res.string.title_download
    },
)

@Composable
private fun ActionIconRow(
    first: FocusRequester,
    watchlisted: Boolean,
    watched: Boolean,
    rating: Int?,
    downloadAvailable: Boolean,
    downloadEnabled: Boolean,
    downloadProgress: Float?,
    keepNext: Boolean?,
    onToggleDownload: () -> Unit,
    onUpdate: (Boolean, Boolean, Int?) -> Unit,
    arrangement: Arrangement.Horizontal,
) {
    var localWatchlisted by remember(watchlisted) { mutableStateOf(watchlisted) }
    var localRating by remember(rating) { mutableStateOf(rating) }
    val liked = localRating == 1
    val disliked = localRating == -1
    Row(
        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(vertical = 8.dp).tvRow(),
        horizontalArrangement = arrangement,
    ) {
        ActionIconButton(
            icon = if (localWatchlisted) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
            label = quayString(if (localWatchlisted) Res.string.title_watchlisted else Res.string.title_watchlist),
            onClick = {
                localWatchlisted = !localWatchlisted
                onUpdate(localWatchlisted, watched, localRating)
            },
            modifier = Modifier.focusRequester(first),
        )
        if (downloadAvailable) DownloadActionButton(downloadEnabled, downloadProgress, keepNext, onToggleDownload)
        ActionIconButton(
            icon = if (liked) Icons.Rounded.ThumbUp else Icons.Outlined.ThumbUp,
            label = quayString(if (liked) Res.string.title_liked else Res.string.title_like),
            active = liked,
            onClick = {
                localRating = if (liked) null else 1
                onUpdate(localWatchlisted, watched, localRating)
            },
        )
        ActionIconButton(
            icon = if (disliked) Icons.Rounded.ThumbDown else Icons.Outlined.ThumbDown,
            label = quayString(if (disliked) Res.string.title_disliked else Res.string.title_dislike),
            active = disliked,
            onClick = {
                localRating = if (disliked) null else -1
                onUpdate(localWatchlisted, watched, localRating)
            },
        )
    }
}

/** A show's keep next switch, only on or off (what it keeps shows on the Downloads page), or a film's download. */
@Composable
private fun DownloadActionButton(enabled: Boolean, progress: Float?, keepNext: Boolean?, onClick: () -> Unit) {
    if (keepNext != null) {
        ActionIconButton(
            icon = Icons.Rounded.Autorenew,
            label = quayString(Res.string.title_keep_next, SMART_DOWNLOAD_WINDOW),
            active = keepNext,
            onClick = onClick,
        )
        return
    }
    val complete = enabled && (progress ?: 0f) >= 1f
    ActionIconButton(
        icon = if (complete) Icons.Rounded.DownloadDone else Icons.Rounded.Download,
        label = downloadActionLabel(enabled, complete, inProgress = progress != null),
        progress = progress?.takeIf { enabled && it < 1f },
        onClick = onClick,
    )
}

@Composable
private fun ActionIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    progress: Float? = null,
) {
    val tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    // On a TV the remote's ring goes between the button and its label.
    val gap = if (LocalTvMode.current) 10.dp else 4.dp
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        Box(
            modifier = Modifier.size(48.dp).clip(CircleShape).tvRememberFocus().clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (progress != null) {
                CircularProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.size(36.dp),
                    strokeWidth = 2.5.dp,
                    color = tint,
                    trackColor = tint.copy(alpha = 0.25f),
                )
            }
            Icon(
                icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(label, style = MaterialTheme.typography.bodySmall, color = tint)
    }
}

@Composable
private fun SeasonEpisodes(
    show: TitleSummary,
    episodes: List<ShowEpisode>,
    nextEpisode: ShowEpisode?,
    episodeProgress: Map<EpisodeId, WatchProgress>,
    processing: Map<String?, VideoProcessing>,
    downloads: Map<String, Float>,
    language: String,
    onDownloadEpisode: ((String) -> Unit)?,
    play: (String, String?, String?, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val seasons = remember(episodes) { episodes.groupBy { it.seasonNumber } }
    // The season picked comes back with the page after a restart.
    var selected by rememberPageSeason(show.id.value)
    var menuOpen by remember { mutableStateOf(false) }
    val season = selected?.takeIf { it in seasons }
        ?: nextEpisode?.seasonNumber?.takeIf { it in seasons }
        ?: seasons.keys.firstOrNull()
        ?: return
    val seasonEpisodes = seasons.getValue(season)
    val showArtwork = titleArtworkUrl(show)
    val rowState = rememberLazyListState()
    LaunchedEffect(season, nextEpisode?.id) {
        if (nextEpisode != null && nextEpisode.seasonNumber == season) {
            val idx = seasonEpisodes.indexOfFirst { it.id == nextEpisode.id }
            if (idx > 0) rowState.scrollToItem(idx)
        }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(gutters(20.dp)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box {
                Surface(
                    onClick = { menuOpen = true },
                    modifier = Modifier.tvRow().tvRememberFocus().tvRingShape(12.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    contentColor = MaterialTheme.colorScheme.primary,
                ) {
                    Row(
                        modifier = Modifier.height(44.dp).padding(start = 16.dp, end = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(quayString(Res.string.title_season, season), style = MaterialTheme.typography.labelLarge)
                        Icon(
                            Icons.Rounded.ArrowDropDown,
                            contentDescription = quayString(Res.string.title_choose_season),
                        )
                    }
                }
                TvLayer { layer ->
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, modifier = layer) {
                        val shown = remember { season }
                        for (number in seasons.keys) {
                            DropdownMenuItem(
                                text = { Text(quayString(Res.string.title_season, number)) },
                                onClick = {
                                    selected = number
                                    menuOpen = false
                                },
                                modifier = Modifier.tvMenuItem(start = number == shown),
                            )
                        }
                    }
                }
            }
            Text(
                "${seasonEpisodes.size} episodes",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ShelfRow(
            state = rowState,
            contentPadding = gutters(20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            remembersCard = true,
        ) {
            items(seasonEpisodes, key = { it.id.value }) { episode ->
                EpisodeCard(
                    titleId = show.id.value,
                    showArtwork = showArtwork,
                    episode = episode,
                    epProgress = episodeProgress[episode.id],
                    processing = processing[episode.id.value],
                    epDownload = episode.videoId?.let { downloads[it.value] },
                    language = language,
                    // A video still being made has nothing to download yet.
                    onDownload = onDownloadEpisode?.takeUnless {
                        episode.live || episode.videoId == null
                    }?.let { download -> { download(episode.id.value) } },
                    play = play,
                )
            }
        }
    }
}

@Composable
internal fun EpisodeCard(
    titleId: String,
    episode: ShowEpisode,
    epProgress: WatchProgress?,
    epDownload: Float?,
    language: String,
    onDownload: (() -> Unit)?,
    play: (String, String?, String?, Boolean) -> Unit,
    processing: VideoProcessing? = null,
    showArtwork: String? = null,
) {
    val number = episodeCode(episode.seasonNumber, episode.episodeNumber).orEmpty()
    val name = episode.name.resolve(language, quayString(Res.string.title_episode, episode.episodeNumber))
    val video = episode.videoId?.value
    val isWatched = epProgress?.watched == true
    val watchFraction = epProgress?.takeIf { !isWatched && it.positionSeconds > 0.0 }?.let { row ->
        val dur = row.durationSeconds ?: episode.runtimeMinutes?.times(60.0)
        if (dur != null && dur > 0.0) (row.positionSeconds / dur).toFloat().coerceIn(0f, 1f) else null
    }
    val motion = rememberCardMotion()
    val subtitle = "$number · $name"
    val still = tmdbArtworkUrl(episode.still, "w300")
    val artwork = still ?: showArtwork
    val placeholder = still == null
    val menu = CardMenuContent(
        header = CardMenuHeader(name, number, artwork, placeholder = placeholder),
        actions = episodeCardActions(
            titleId = titleId,
            episodeId = episode.id.value,
            watched = isWatched,
            inProgress = watchFraction != null,
            onPlay = video?.let { id -> { fromStart: Boolean -> play(id, episode.id.value, subtitle, fromStart) } },
            onDownload = onDownload.takeIf { epDownload == null },
        ),
    )
    MediaCard(
        motion = motion,
        onClick = { if (video != null) play(video, episode.id.value, subtitle, false) },
        menu = menu,
        modifier = Modifier.width(220.dp),
        enabled = video != null,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CardArtwork(motion, cornerRadius = 20.dp, modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                ArtworkImage(
                    model = artwork,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().cardArtworkZoom(motion).episodePlaceholder(placeholder),
                )
                if (isWatched) {
                    Box(
                        modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                            .size(28.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.CheckCircle,
                            contentDescription = quayString(Res.string.title_watched),
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                if (video != null && onDownload != null) {
                    EpisodeDownloadBadge(
                        downloadProgress = epDownload,
                        onDownload = onDownload,
                        modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                    )
                }
                watchFraction?.let { WatchProgressBar(it, Modifier.align(Alignment.BottomStart), motion) }
                EpisodeStatusBadge(
                    processing = processing,
                    available = video != null,
                    airDate = episode.airDate,
                    modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
                )
            }
            Column(Modifier.padding(horizontal = 4.dp)) {
                CardText(
                    text = name,
                    motion = motion,
                    style = MaterialTheme.typography.titleSmall,
                    restColor = MaterialTheme.colorScheme.onSurface,
                    liftColor = Color.White,
                )
                val info = listOfNotNull(
                    number,
                    episode.runtimeMinutes?.let { quayString(Res.string.title_minutes, it) },
                )
                CardText(
                    text = info.joinToString(" · "),
                    motion = motion,
                    style = MaterialTheme.typography.bodySmall,
                    restColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    liftColor = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun EpisodeDownloadBadge(downloadProgress: Float?, onDownload: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.size(28.dp).clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.55f))
            .clickable(onClick = onDownload),
        contentAlignment = Alignment.Center,
    ) {
        if (downloadProgress != null && downloadProgress < 1f) {
            CircularProgressIndicator(
                progress = { downloadProgress },
                modifier = Modifier.size(22.dp),
                strokeWidth = 2.dp,
                color = Color.White,
                trackColor = Color.White.copy(alpha = 0.25f),
            )
        }
        Icon(
            if ((downloadProgress ?: 0f) >= 1f) Icons.Rounded.DownloadDone else Icons.Rounded.Download,
            contentDescription = quayString(Res.string.title_download_episode),
            tint = Color.White,
            modifier = Modifier.size(16.dp),
        )
    }
}

/** The height of [TitleStickyHeader] below the safe area. */
private val StickyHeaderHeight = 80.dp

/**
 * Compact header that fades and slides in once the hero's title has scrolled away: the title's logo (or its name
 * without one) over a live blur of the content scrolling beneath it, sharing the screen's floating back button.
 */
@Composable
private fun TitleStickyHeader(
    name: String,
    logoPath: String?,
    listState: LazyListState,
    hazeState: HazeState,
    collapseAfter: Dp,
) {
    val thresholdPx = with(LocalDensity.current) { collapseAfter.toPx() }
    val collapsed by remember(listState, thresholdPx) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > thresholdPx }
    }
    val progress = animateFloatAsState(
        targetValue = if (collapsed) 1f else 0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "title-header",
    )
    val shown by remember { derivedStateOf { progress.value > 0f } }
    if (!shown) return
    val page = pagePadding()
    val direction = LocalLayoutDirection.current

    val background = MaterialTheme.colorScheme.background
    val hairline = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val style = remember(background) {
        HazeBlurStyle {
            blurRadius(28.dp)
            noiseFactor(0.04f)
            backgroundColor(background)
            colorEffects(listOf(HazeColorEffect.tint(background.copy(alpha = 0.58f))))
            fallbackColorEffect(HazeColorEffect.tint(background.copy(alpha = 0.94f)))
        }
    }
    Box(
        Modifier.fillMaxWidth()
            .graphicsLayer { alpha = progress.value }
            .then(
                // A TV's web engine can't afford the live blur: the header is the opaque fallback there.
                if (LocalTvMode.current) {
                    Modifier.background(background.copy(alpha = 0.94f))
                } else {
                    Modifier.hazeBlur(input = HazeInput.Sources(hazeState), style = style)
                },
            )
            .drawBehind {
                val y = size.height - 0.5f
                drawLine(hairline, start = Offset(0f, y), end = Offset(size.width, y), strokeWidth = 1f)
            }
            .padding(top = page.calculateTopPadding())
            .height(StickyHeaderHeight),
    ) {
        StickyHeaderTitle(
            name,
            logoPath,
            Modifier.align(Alignment.CenterStart)
                .padding(
                    start = page.calculateStartPadding(direction) + 80.dp,
                    end = page.calculateEndPadding(direction) + 24.dp,
                )
                .graphicsLayer {
                    val p = progress.value
                    translationY = (1f - p) * 16.dp.toPx()
                    alpha = p
                },
        )
    }
}

/** The sticky header's title: the logo, fitted to the bar, or the name when there is no logo or it fails. */
@Composable
private fun StickyHeaderTitle(name: String, logoPath: String?, modifier: Modifier = Modifier) {
    val logoUrl = tmdbLogoUrl(logoPath)
    var logoFailed by remember(logoUrl) { mutableStateOf(false) }
    if (logoUrl != null && !logoFailed) {
        TitleLogoImage(
            url = logoUrl,
            contentDescription = name,
            alignment = Alignment.CenterStart,
            background = MaterialTheme.colorScheme.surface,
            onError = { logoFailed = true },
            modifier = modifier.height(40.dp).widthIn(max = 220.dp),
        )
    } else {
        Text(
            name,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}

/** The secondary actions of an episode card: play or resume it, mark it watched or not, and download it. */
@Composable
private fun episodeCardActions(
    titleId: String,
    episodeId: String,
    watched: Boolean,
    inProgress: Boolean,
    onPlay: ((fromStart: Boolean) -> Unit)?,
    onDownload: (() -> Unit)?,
): List<CardAction> {
    val actions = LocalTitleActions.current
    val play = quayString(if (inProgress) Res.string.card_resume else Res.string.card_play)
    val playFromStart = quayString(Res.string.card_play_from_start)
    val markWatched = quayString(if (watched) Res.string.card_mark_unwatched else Res.string.card_mark_watched)
    val download = quayString(Res.string.title_download_episode)
    return buildList {
        if (onPlay != null) {
            add(CardAction(play, Icons.Rounded.PlayArrow) { onPlay(false) })
            if (inProgress) add(CardAction(playFromStart, Icons.Rounded.Replay) { onPlay(true) })
        }
        if (actions != null) {
            add(
                CardAction(
                    markWatched,
                    if (watched) Icons.Rounded.RemoveDone else Icons.Rounded.CheckCircle,
                    startsGroup = isNotEmpty(),
                ) { actions.setEpisodeWatched(titleId, episodeId, !watched) },
            )
        }
        if (onDownload !=
            null
        ) {
            add(CardAction(download, Icons.Rounded.Download, startsGroup = isNotEmpty(), onClick = onDownload))
        }
    }
}
