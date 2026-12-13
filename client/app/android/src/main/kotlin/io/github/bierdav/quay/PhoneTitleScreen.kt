package io.github.bierdav.quay

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.material.icons.rounded.ThumbDownOffAlt
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material.icons.rounded.ThumbUpOffAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.ImportTMDBInputBody
import quay.api.generated.models.PutTitlePreferenceInputBody
import quay.data.db.SelectShowEpisodes
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.repository.LibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.LocalPageBackgroundSetter
import quay.ui.shared.TitleArtwork
import quay.ui.shared.titleContainerSharedBounds
import quay.ui.shared.tmdbArtworkUrl

private data class TitleScreenData(
    val title: quay.data.model.TitleDetail?,
    val videos: List<quay.data.db.SelectPlayableVideos>?,
    val episodes: List<SelectShowEpisodes>,
    val progress: List<quay.data.db.SelectForTitle>,
    val syncedPref: quay.data.db.Title_preferences?,
)

@Composable
private fun rememberTitleScreenData(
    titleId: String,
    store: ProfileSyncStore,
    library: LibraryRepository,
): TitleScreenData {
    val title by remember(library, titleId) { library.watchTitle(TitleId(titleId)) }
        .collectAsStateWithLifecycle(initialValue = null)
    val videos by remember(store, titleId) {
        store.session.database.titlesQueries.selectPlayableVideos(titleId).asFlow().mapToList(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null)
    val episodes by remember(store, titleId) {
        store.session.database.titlesQueries.selectShowEpisodes(titleId).asFlow().mapToList(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val progress by remember(store, titleId) {
        store.session.database.progressQueries.selectForTitle(store.profileId.value, titleId)
            .asFlow()
            .mapToList(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val syncedPref by remember(store, titleId) {
        store.session.database.preferencesQueries.selectForTitle(store.profileId.value, titleId)
            .asFlow()
            .mapToOneOrNull(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null)
    return TitleScreenData(title, videos, episodes, progress, syncedPref)
}

@Suppress("CyclomaticComplexMethod")
@Composable
internal fun PhoneTitleScreen(
    titleId: String,
    store: ProfileSyncStore,
    library: LibraryRepository,
    phoneAuth: PhoneAuth,
    summary: TitleSummary?,
    onOpenTitle: (String) -> Unit,
    onBack: () -> Unit,
) {
    val (title, videos, episodes, progress, syncedPref) = rememberTitleScreenData(titleId, store, library)
    val hasInProgress = remember(progress) { progress.any { it.position_seconds > 0.0 && !it.watched } }
    val episodeProgress = remember(progress) {
        progress.mapNotNull { row -> row.episode_id?.let { it to row } }.toMap()
    }
    val allDownloads by PhoneDownloads.progress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(episodes) {
        PhoneDownloads.refreshCompleted(context, episodes.mapNotNull { it.video_id })
    }
    val episodeDownloadProgress = remember(episodes, allDownloads) {
        episodes.mapNotNull { ep -> ep.video_id?.let { vid -> allDownloads[vid]?.let { ep.id to it } } }.toMap()
    }
    val downloadEnabled = episodeDownloadProgress.isNotEmpty()
    val overallDownloadProgress = remember(episodeDownloadProgress) {
        episodeDownloadProgress.takeIf { it.isNotEmpty() }?.values?.average()?.toFloat()
    }
    val language = LocalLocale.current.platformLocale.language
    val artwork = title?.summary ?: summary
    val name = artwork?.let { it.name.resolve(language, it.originalTitle) }.orEmpty()
    val artworkUrl = remember(artwork) {
        artwork?.let { tmdbArtworkUrl(it.backdrop, "w780") ?: tmdbArtworkUrl(it.poster.resolve("en"), "w780") }
    }
    val recommendations = rememberTitleRecommendations(titleId, artwork?.kind, phoneAuth)
    val dynamicScheme = rememberTitleColorScheme(titleId, artworkUrl)
    val setPageBackground = LocalPageBackgroundSetter.current
    LaunchedEffect(dynamicScheme.background) { setPageBackground(dynamicScheme.background) }

    fun play(videoId: String, episodeId: String? = null, episode: String? = null) {
        if (episodeId != null && episodes.isNotEmpty()) {
            val refs = episodes.map {
                quay.data.model.EpisodeRef(it.id, it.season_number.toInt(), it.episode_number.toInt(), it.video_id)
            }
            val plan = quay.data.model.smartDownloadPlan(refs, episodeId, allDownloads.keys)
            plan.toDeleteVideoIds.forEach { PhoneDownloads.remove(context, it) }
            plan.toDownload.forEach { next ->
                val vid = next.videoId ?: return@forEach
                PhoneDownloads.enqueue(
                    context,
                    phoneAuth,
                    scope,
                    vid,
                    "$name S${next.seasonNumber}E${next.episodeNumber}",
                )
            }
        }
        context.startActivity(
            PhonePlaybackActivity.intent(
                context,
                PlaybackSlot(store.profileId.value, titleId, episodeId, videoId),
                name,
                episode,
            ),
        )
    }

    val firstPlayable = videos?.firstOrNull()
    val watchNowSubtitle = firstPlayable?.let { formatEpisodeCode(it.season_number, it.episode_number) ?: "Quay" }
    val watchNowAction: (() -> Unit)? = firstPlayable?.let { video ->
        { play(video.id, video.episode_id, formatEpisodeCode(video.season_number, video.episode_number)) }
    }
    val openTrailer: (() -> Unit)? = name.takeIf { it.isNotBlank() }?.let { titleName ->
        { openYoutubeTrailer(context, titleName, artwork?.year) }
    }

    MaterialTheme(colorScheme = dynamicScheme) {
        Surface(
            modifier = Modifier.fillMaxSize().titleContainerSharedBounds(titleId, RoundedCornerShape(20.dp)),
            color = MaterialTheme.colorScheme.background,
        ) {
            Box(Modifier.fillMaxSize()) {
                TitleDetailBody(
                    titleId = titleId,
                    artwork = artwork,
                    title = title,
                    name = name,
                    language = language,
                    videos = videos,
                    episodes = episodes,
                    episodeProgress = episodeProgress,
                    downloadProgress = episodeDownloadProgress,
                    downloadEnabled = downloadEnabled,
                    overallDownloadProgress = overallDownloadProgress,
                    onToggleDownload = {
                        toggleShowDownloads(
                            context = context,
                            phoneAuth = phoneAuth,
                            scope = scope,
                            episodes = episodes,
                            episodeProgress = episodeProgress,
                            downloadEnabled = downloadEnabled,
                        )
                    },
                    onDownloadEpisode = { epId ->
                        toggleSingleEpisodeDownload(context, phoneAuth, scope, episodes, allDownloads, epId)
                    },
                    hasInProgress = hasInProgress,
                    watchNowSubtitle = watchNowSubtitle,
                    onWatchNow = watchNowAction,
                    onOpenTrailer = openTrailer,
                    syncedPref = syncedPref,
                    recommendations = recommendations,
                    onUpdatePreference = { wl, wd, rt ->
                        scope.launch { saveTitlePreference(phoneAuth, titleId, wl, wd, rt) }
                    },
                    onSelectRecommendation = { item ->
                        scope.launch { importCatalogItem(phoneAuth, item)?.let(onOpenTitle) }
                    },
                    onPlay = ::play,
                )
                Surface(
                    modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(16.dp),
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    shape = CircleShape,
                ) {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
                }
            }
        }
    }
}

@Composable
private fun rememberTitleRecommendations(
    titleId: String,
    kind: TitleKind?,
    phoneAuth: PhoneAuth,
): List<CatalogItemDTO> {
    var recommendations by remember(titleId) { mutableStateOf<List<CatalogItemDTO>>(emptyList()) }
    LaunchedEffect(titleId, kind) {
        if (kind == TitleKind.SHOW) {
            runCatching { phoneAuth.withSignedInApi { it.catalog.syncShowSeasons(titleId) } }
        }
    }
    LaunchedEffect(titleId) {
        recommendations = runCatching {
            phoneAuth.withSignedInApi { it.catalog.listTitleRecommendations(titleId).body().items }
        }.getOrDefault(emptyList())
    }
    return recommendations
}

private fun toggleShowDownloads(
    context: android.content.Context,
    phoneAuth: PhoneAuth,
    scope: kotlinx.coroutines.CoroutineScope,
    episodes: List<SelectShowEpisodes>,
    episodeProgress: Map<String, quay.data.db.SelectForTitle>,
    downloadEnabled: Boolean,
) {
    if (downloadEnabled) {
        episodes.mapNotNull { it.video_id }.forEach { PhoneDownloads.remove(context, it) }
        return
    }
    episodes.filter { ep -> ep.video_id != null && episodeProgress[ep.id]?.watched != true }
        .take(5)
        .forEach { ep -> ep.video_id?.let { PhoneDownloads.enqueue(context, phoneAuth, scope, it) } }
}

private fun toggleSingleEpisodeDownload(
    context: android.content.Context,
    phoneAuth: PhoneAuth,
    scope: kotlinx.coroutines.CoroutineScope,
    episodes: List<SelectShowEpisodes>,
    allDownloads: Map<String, Float>,
    episodeId: String,
) {
    val videoId = episodes.firstOrNull { it.id == episodeId }?.video_id ?: return
    if (allDownloads[videoId] != null) {
        PhoneDownloads.remove(context, videoId)
    } else {
        PhoneDownloads.enqueue(context, phoneAuth, scope, videoId)
    }
}

private suspend fun saveTitlePreference(
    phoneAuth: PhoneAuth,
    titleId: String,
    watchlisted: Boolean,
    watched: Boolean,
    rating: Int?,
) {
    runCatching {
        phoneAuth.withSignedInApi { api ->
            api.progress.putTitlePreference(
                titleId,
                PutTitlePreferenceInputBody(watched = watched, watchlisted = watchlisted, rating = rating),
            )
        }
    }
}

private suspend fun importCatalogItem(phoneAuth: PhoneAuth, item: CatalogItemDTO): String? = runCatching {
    phoneAuth.withSignedInApi { api ->
        val kind = if (item.kind == CatalogItemDTO.Kind.SHOW) {
            ImportTMDBInputBody.Kind.SHOW
        } else {
            ImportTMDBInputBody.Kind.MOVIE
        }
        api.catalog.importTMDBTitle(ImportTMDBInputBody(kind, item.tmdbId)).body().titleId
    }
}.getOrNull()

@Composable
private fun TitleDetailBody(
    titleId: String,
    artwork: TitleSummary?,
    title: quay.data.model.TitleDetail?,
    name: String,
    language: String,
    videos: List<quay.data.db.SelectPlayableVideos>?,
    episodes: List<SelectShowEpisodes>,
    episodeProgress: Map<String, quay.data.db.SelectForTitle>,
    downloadProgress: Map<String, Float>,
    downloadEnabled: Boolean,
    overallDownloadProgress: Float?,
    onToggleDownload: () -> Unit,
    onDownloadEpisode: (String) -> Unit,
    hasInProgress: Boolean,
    watchNowSubtitle: String?,
    onWatchNow: (() -> Unit)?,
    onOpenTrailer: (() -> Unit)?,
    syncedPref: quay.data.db.Title_preferences?,
    recommendations: List<CatalogItemDTO>,
    onUpdatePreference: (Boolean, Boolean, Int?) -> Unit,
    onSelectRecommendation: (CatalogItemDTO) -> Unit,
    onPlay: (String, String?, String?) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize()
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom),
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { TitleHero(artwork, onOpenTrailer = onOpenTrailer) }
        item {
            TitleSummaryHeader(
                name = name,
                metadata = listOfNotNull(artwork?.year?.toString()) +
                    title?.genres.orEmpty().map { it.resolve(language) }.filter { it.isNotBlank() },
                overview = title?.overview?.resolve(language).orEmpty(),
                watchNowLabel = if (hasInProgress) "Continue watching" else "Watch now",
                watchNowSubtitle = watchNowSubtitle,
                onWatchNow = onWatchNow,
                watchlisted = syncedPref?.watchlisted == true,
                watched = syncedPref?.watched == true,
                rating = syncedPref?.rating?.toInt(),
                downloadEnabled = downloadEnabled,
                downloadProgress = overallDownloadProgress,
                onToggleDownload = onToggleDownload,
                onUpdatePreference = onUpdatePreference,
            )
        }
        when {
            artwork?.kind == TitleKind.SHOW -> item {
                PhoneSeasonEpisodes(
                    titleId = titleId,
                    episodes = episodes,
                    episodeProgress = episodeProgress,
                    downloadProgress = downloadProgress,
                    language = language,
                    onDownloadEpisode = onDownloadEpisode,
                    play = onPlay,
                )
            }

            videos == null -> item {
                Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }

            videos.isEmpty() -> item {
                Text(
                    "No video is available yet.",
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (recommendations.isNotEmpty()) {
            item {
                CatalogRecommendationRow(
                    title = "More like this",
                    items = recommendations,
                    onSelect = onSelectRecommendation,
                )
            }
        }
        item {
            TitleImportantInfo(
                originalTitle = artwork?.originalTitle,
                year = artwork?.year,
                runtimeMinutes = title?.runtimeMinutes,
                status = title?.status,
                genres = title?.genres.orEmpty().map { it.resolve(language) }.filter { it.isNotBlank() },
            )
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

private fun openYoutubeTrailer(context: android.content.Context, name: String, year: Int?) {
    val query = listOfNotNull(name, year?.toString(), "trailer").joinToString(" ")
    val uri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))
    val youtubeIntent = Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.youtube")
    if (runCatching { context.startActivity(youtubeIntent) }.isFailure) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
    }
}

private fun formatEpisodeCode(season: Long?, episode: Long?): String? {
    if (season == null || episode == null) return null
    return "S" + season.toString().padStart(2, '0') + "E" + episode.toString().padStart(2, '0')
}

@Composable
private fun rememberTitleColorScheme(titleId: String, artworkUrl: String?): ColorScheme {
    val context = LocalContext.current
    var seedColor by remember(titleId) { mutableStateOf<Color?>(null) }
    LaunchedEffect(artworkUrl) {
        if (artworkUrl == null) return@LaunchedEffect
        seedColor = withContext(Dispatchers.IO) {
            val request = ImageRequest.Builder(context)
                .data(artworkUrl)
                .size(64, 64)
                .allowHardware(false)
                .build()
            val result = SingletonImageLoader.get(context).execute(request) as? SuccessResult
            result?.image?.toBitmap()?.extractAccentColor()
        }
    }
    val baseScheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme.defaultEffectsSpec<Color>()
    // Ground-truth Google TV tonal ratios measured from Pixel 11 Pro screenshot:
    // background ~4% tint (#0E0F09), primary pastel (#C3CC93), onPrimary dark (#2B3014), surfaceContainer (#25271B).
    val animatedBackground by animateColorAsState(
        targetValue = seedColor?.let { lerp(Color(0xFF0A0A0C), it, 0.06f) } ?: baseScheme.background,
        animationSpec = motion,
        label = "title-background",
    )
    val animatedPrimary by animateColorAsState(
        targetValue = seedColor?.let { lerp(it, Color.White, 0.52f) } ?: baseScheme.primary,
        animationSpec = motion,
        label = "title-primary",
    )
    val animatedOnPrimary by animateColorAsState(
        targetValue = seedColor?.let { lerp(it, Color.Black, 0.78f) } ?: baseScheme.onPrimary,
        animationSpec = motion,
        label = "title-on-primary",
    )
    val animatedSurfaceContainer by animateColorAsState(
        targetValue = seedColor?.let { lerp(Color(0xFF1A1B18), it, 0.14f) } ?: baseScheme.surfaceContainer,
        animationSpec = motion,
        label = "title-surface-container",
    )
    val animatedOnSurfaceVariant by animateColorAsState(
        targetValue = seedColor?.let { lerp(Color(0xFFD2D2D6), it, 0.24f) } ?: Color(0xFFD2D2D6),
        animationSpec = motion,
        label = "title-on-surface-variant",
    )
    return baseScheme.copy(
        primary = animatedPrimary,
        onPrimary = animatedOnPrimary,
        primaryContainer = animatedSurfaceContainer,
        onPrimaryContainer = animatedPrimary,
        secondaryContainer = animatedSurfaceContainer,
        background = animatedBackground,
        surface = animatedBackground,
        surfaceContainer = animatedSurfaceContainer,
        onSurfaceVariant = animatedOnSurfaceVariant,
    )
}

@Composable
private fun TitleHero(artwork: TitleSummary?, onOpenTrailer: (() -> Unit)?) {
    // Ground-truth Google TV hero height: 400dp (1200px @ 480dpi) with fade ending right above the title.
    Box(Modifier.fillMaxWidth().height(400.dp)) {
        artwork?.let { TitleArtwork(it, Modifier.fillMaxSize(), shared = false) }
        Box(
            Modifier.matchParentSize().background(
                Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = 0.24f),
                    0.25f to Color.Transparent,
                    0.62f to Color.Transparent,
                    0.86f to MaterialTheme.colorScheme.background.copy(alpha = 0.82f),
                    0.98f to MaterialTheme.colorScheme.background,
                    1f to MaterialTheme.colorScheme.background,
                ),
            ),
        )
        if (onOpenTrailer != null) {
            Surface(
                onClick = onOpenTrailer,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f),
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                    Text("Trailer", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun TitleSummaryHeader(
    name: String,
    metadata: List<String>,
    overview: String,
    watchNowLabel: String,
    watchNowSubtitle: String?,
    onWatchNow: (() -> Unit)?,
    watchlisted: Boolean,
    watched: Boolean,
    rating: Int?,
    downloadEnabled: Boolean,
    downloadProgress: Float?,
    onToggleDownload: () -> Unit,
    onUpdatePreference: (Boolean, Boolean, Int?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            name,
            style = MaterialTheme.typography.displayMedium.copy(
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-0.8).sp,
            ),
            textAlign = TextAlign.Center,
        )
        if (metadata.isNotEmpty()) {
            Text(
                metadata.joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (overview.isNotBlank()) {
            val expandable = overview.length > 140
            val interactionSource = remember { MutableInteractionSource() }
            Column(
                modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp).padding(top = 6.dp)
                    .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
                    .clickable(
                        enabled = expandable,
                        interactionSource = interactionSource,
                        indication = null,
                    ) { expanded = !expanded },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    overview,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Start,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (expandable) {
                    Text(
                        text = if (expanded) "Less" else "More",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
        }
        if (onWatchNow != null) {
            WatchNowPill(label = watchNowLabel, subtitle = watchNowSubtitle, onClick = onWatchNow)
        }
        ActionIconRow(
            watchlisted = watchlisted,
            watched = watched,
            rating = rating,
            downloadEnabled = downloadEnabled,
            downloadProgress = downloadProgress,
            onToggleDownload = onToggleDownload,
            onUpdate = onUpdatePreference,
        )
    }
}

@Composable
private fun WatchNowPill(label: String, subtitle: String?, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp).padding(top = 8.dp).height(60.dp),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) {
        Box(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
            Box(
                Modifier.align(Alignment.CenterStart).size(40.dp)
                    .background(MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(
                Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                subtitle?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.78f),
                    )
                }
            }
        }
    }
}

private fun downloadActionLabel(enabled: Boolean, complete: Boolean): String = when {
    complete -> "Downloaded"
    enabled -> "Downloading"
    else -> "Download"
}

@Composable
private fun ActionIconRow(
    watchlisted: Boolean,
    watched: Boolean,
    rating: Int?,
    downloadEnabled: Boolean,
    downloadProgress: Float?,
    onToggleDownload: () -> Unit,
    onUpdate: (Boolean, Boolean, Int?) -> Unit,
) {
    var localWatchlisted by remember(watchlisted) { mutableStateOf(watchlisted) }
    var localRating by remember(rating) { mutableStateOf(rating) }
    val downloadComplete = downloadEnabled && (downloadProgress ?: 0f) >= 1f
    val liked = localRating == 1
    val disliked = localRating == -1
    Row(
        modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        ActionIconButton(
            icon = if (localWatchlisted) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
            label = if (localWatchlisted) "Watchlisted" else "Watchlist",
            onClick = {
                localWatchlisted = !localWatchlisted
                onUpdate(localWatchlisted, watched, localRating)
            },
        )
        ActionIconButton(
            icon = if (downloadComplete) Icons.Rounded.DownloadDone else Icons.Rounded.Download,
            label = downloadActionLabel(downloadEnabled, downloadComplete),
            progress = downloadProgress?.takeIf { downloadEnabled && it < 1f },
            onClick = onToggleDownload,
        )
        ActionIconButton(
            icon = if (liked) Icons.Rounded.ThumbUp else Icons.Rounded.ThumbUpOffAlt,
            label = if (liked) "Liked" else "Like",
            onClick = {
                localRating = if (liked) null else 1
                onUpdate(localWatchlisted, watched, localRating)
            },
        )
        ActionIconButton(
            icon = if (disliked) Icons.Rounded.ThumbDown else Icons.Rounded.ThumbDownOffAlt,
            label = if (disliked) "Disliked" else "Dislike",
            onClick = {
                localRating = if (disliked) null else -1
                onUpdate(localWatchlisted, watched, localRating)
            },
        )
    }
}

@Composable
private fun ActionIconButton(icon: ImageVector, label: String, onClick: () -> Unit, progress: Float? = null) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (progress != null) {
                CircularProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.size(36.dp),
                    strokeWidth = 2.5.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    trackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f),
                )
            }
            Icon(
                icon,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TitleImportantInfo(
    originalTitle: String?,
    year: Int?,
    runtimeMinutes: Int?,
    status: String?,
    genres: List<String>,
) {
    val rows = listOfNotNull(
        originalTitle?.takeIf { it.isNotBlank() }?.let { "Original title" to it },
        year?.let { "Release year" to it.toString() },
        runtimeMinutes?.takeIf { it > 0 }?.let { "Runtime" to "$it min" },
        status?.takeIf { it.isNotBlank() }?.let { "Status" to it },
        genres.takeIf { it.isNotEmpty() }?.let { "Genres" to it.joinToString(", ") },
    )
    if (rows.isEmpty()) return
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Important information", style = MaterialTheme.typography.titleMedium)
        for ((label, value) in rows) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(16.dp))
                Text(value, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
            }
        }
    }
}

private fun Bitmap.extractAccentColor(): Color? {
    var rSum = 0L
    var gSum = 0L
    var bSum = 0L
    var weightSum = 0L
    val stepX = (width / 12).coerceAtLeast(1)
    val stepY = (height / 12).coerceAtLeast(1)
    for (y in 0 until height step stepY) {
        for (x in 0 until width step stepX) {
            val pixel = getPixel(x, y)
            val r = android.graphics.Color.red(pixel)
            val g = android.graphics.Color.green(pixel)
            val b = android.graphics.Color.blue(pixel)
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            val chroma = max - min
            if (max < 40) continue
            val weight = (1 + chroma / 16).toLong()
            rSum += r * weight
            gSum += g * weight
            bSum += b * weight
            weightSum += weight
        }
    }
    if (weightSum == 0L) return null
    return Color((rSum / weightSum).toInt(), (gSum / weightSum).toInt(), (bSum / weightSum).toInt())
}

@Composable
private fun PhoneSeasonEpisodes(
    titleId: String,
    episodes: List<SelectShowEpisodes>,
    episodeProgress: Map<String, quay.data.db.SelectForTitle>,
    downloadProgress: Map<String, Float>,
    language: String,
    onDownloadEpisode: (String) -> Unit,
    play: (String, String?, String?) -> Unit,
) {
    val seasons = remember(episodes) { episodes.groupBy { it.season_number } }
    val nextEpisode = remember(episodes, episodeProgress) {
        episodes.firstOrNull { ep ->
            val p = episodeProgress[ep.id]
            p != null && p.position_seconds > 0.0 && !p.watched
        } ?: episodes.firstOrNull { ep ->
            episodeProgress[ep.id]?.watched != true && ep.video_id != null
        } ?: episodes.firstOrNull { ep ->
            episodeProgress[ep.id]?.watched != true
        } ?: episodes.firstOrNull()
    }
    var selected by rememberSaveable(titleId) { mutableStateOf<Long?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    val season = selected?.takeIf { it in seasons }
        ?: nextEpisode?.season_number?.takeIf { it in seasons }
        ?: seasons.keys.firstOrNull()
        ?: return
    val seasonEpisodes = seasons.getValue(season)
    val rowState = rememberLazyListState()
    LaunchedEffect(season, nextEpisode?.id) {
        if (nextEpisode != null && nextEpisode.season_number == season) {
            val idx = seasonEpisodes.indexOfFirst { it.id == nextEpisode.id }
            if (idx > 0) rowState.scrollToItem(idx)
        }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box {
                Surface(
                    onClick = { menuOpen = true },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    contentColor = MaterialTheme.colorScheme.primary,
                ) {
                    Row(
                        modifier = Modifier.height(44.dp).padding(start = 16.dp, end = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("Season $season", style = MaterialTheme.typography.labelLarge)
                        Icon(Icons.Rounded.ArrowDropDown, contentDescription = "Choose season")
                    }
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    for (number in seasons.keys) {
                        DropdownMenuItem(
                            text = { Text("Season $number") },
                            onClick = {
                                selected = number
                                menuOpen = false
                            },
                        )
                    }
                }
            }
            Text(
                "${seasonEpisodes.size} episodes",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LazyRow(
            state = rowState,
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(seasonEpisodes, key = { it.id }) { episode ->
                EpisodeCard(
                    season = season,
                    episode = episode,
                    epProgress = episodeProgress[episode.id],
                    epDownload = downloadProgress[episode.id],
                    language = language,
                    onDownload = { onDownloadEpisode(episode.id) },
                    play = play,
                )
            }
        }
    }
}

@Composable
private fun EpisodeCard(
    season: Long,
    episode: SelectShowEpisodes,
    epProgress: quay.data.db.SelectForTitle?,
    epDownload: Float?,
    language: String,
    onDownload: () -> Unit,
    play: (String, String?, String?) -> Unit,
) {
    val number = "S" + season.toString().padStart(2, '0') + "E" + episode.episode_number.toString().padStart(2, '0')
    val name = episode.name.resolve(language, "Episode " + episode.episode_number)
    val video = episode.video_id
    val thumbShape = RoundedCornerShape(20.dp)
    val isWatched = epProgress?.watched == true
    val watchFraction = epProgress?.takeIf { !isWatched && it.position_seconds > 0.0 }?.let { row ->
        val dur = row.duration_seconds ?: episode.runtime_minutes?.times(60.0)
        if (dur != null && dur > 0.0) (row.position_seconds / dur).toFloat().coerceIn(0f, 1f) else null
    }
    Column(
        modifier = Modifier.width(220.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = video != null) {
                if (video != null) play(video, episode.id, "$number · $name")
            },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .clip(thumbShape)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .border(1.dp, Color.White.copy(alpha = 0.14f), thumbShape),
        ) {
            AsyncImage(
                model = tmdbArtworkUrl(episode.still, "w300"),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (isWatched) {
                Box(
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                        .size(28.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Rounded.CheckCircle,
                        contentDescription = "Watched",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            if (video != null) {
                EpisodeDownloadBadge(
                    downloadProgress = epDownload,
                    onDownload = onDownload,
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                )
            }
            if (watchFraction != null) {
                Box(
                    modifier = Modifier.align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color.White.copy(alpha = 0.25f)),
                ) {
                    Box(Modifier.fillMaxWidth(watchFraction).height(3.dp).background(Color.White))
                }
            }
        }
        Column(Modifier.padding(horizontal = 4.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val info = listOfNotNull(
                number,
                episode.runtime_minutes?.let { "$it min" },
                "Unavailable".takeIf { video == null },
            )
            Text(
                info.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
            contentDescription = "Download episode",
            tint = Color.White,
            modifier = Modifier.size(16.dp),
        )
    }
}
