package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.rounded.BookmarkAdded
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.ImportTMDBInputBody
import quay.api.generated.models.PutTitlePreferenceInputBody
import quay.data.db.SelectById
import quay.data.db.SelectShowEpisodes
import quay.data.model.EpisodeProgressRef
import quay.data.model.EpisodeRef
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.model.resolveNextEpisodePivot
import quay.data.model.smartDownloadPlan
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.tmdbArtworkUrl

private data class SharedTitleData(
    val detail: SelectById? = null,
    val episodes: List<SelectShowEpisodes> = emptyList(),
    val progressByEpisode: Map<String, EpisodeProgressRef> = emptyMap(),
    val watchlisted: Boolean = false,
    val rating: Int? = null,
    val movieVideoId: String? = null,
    val recommendations: List<CatalogItemDTO> = emptyList(),
)

@Suppress("CyclomaticComplexMethod", "LongMethod")
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SharedTitleScreen(
    titleId: String,
    summary: TitleSummary?,
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    onOpenTitle: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    language: String = "en",
) {
    val scope = rememberCoroutineScope()
    val downloadProgress by platform.downloadProgress.collectAsStateWithLifecycle()
    var data by remember(titleId) { mutableStateOf(SharedTitleData()) }

    LaunchedEffect(titleId) {
        val db = store.session.database
        val pid = store.profileId.value
        val loaded = withContext(Dispatchers.IO) {
            val detail = runCatching { db.titlesQueries.selectById(titleId).awaitAsOneOrNull() }.getOrNull()
            val episodes = runCatching { db.titlesQueries.selectShowEpisodes(titleId).awaitAsList() }
                .getOrDefault(emptyList())
            val videos = runCatching { db.titlesQueries.selectPlayableVideos(titleId).awaitAsList() }
                .getOrDefault(emptyList())
            val prog = runCatching { db.progressQueries.selectByProfile(pid).awaitAsList() }
                .getOrDefault(emptyList())
                .filter { it.title_id == titleId && it.episode_id != null }
                .associate { row ->
                    val frac = row.duration_seconds?.takeIf { it > 0.0 }
                        ?.let { (row.position_seconds / it).coerceIn(0.0, 1.0) } ?: 0.0
                    row.episode_id!! to
                        EpisodeProgressRef(row.episode_id!!, row.watched, frac, row.updated_at.toString())
                }
            val pref = runCatching { db.preferencesQueries.selectForTitle(pid, titleId).awaitAsOneOrNull() }
                .getOrNull()
            SharedTitleData(
                detail = detail,
                episodes = episodes,
                progressByEpisode = prog,
                watchlisted = pref?.watchlisted == true,
                rating = pref?.rating?.toInt(),
                movieVideoId = videos.firstOrNull { it.episode_id == null }?.id,
            )
        }
        data = loaded
        platform.refreshCompletedDownloads(
            loaded.episodes.mapNotNull { it.video_id } + listOfNotNull(loaded.movieVideoId),
        )
        if (loaded.detail?.kind == TitleKind.SHOW) {
            runCatching { platform.withApi { it.catalog.syncShowSeasons(titleId) } }
        }
        val recs = runCatching {
            platform.withApi { it.catalog.listTitleRecommendations(titleId).body().items }
        }.getOrDefault(emptyList())
        data = data.copy(recommendations = recs)
    }

    val titleName = data.detail?.name?.resolve(language, data.detail?.original_title.orEmpty())
        ?: summary?.name?.resolve(language, summary.originalTitle)
        ?: "Loading…"
    val backdrop = data.detail?.backdrop ?: summary?.backdrop ?: data.detail?.poster?.resolve(language)
        ?: summary?.poster?.resolve(language)
    val seasons = remember(data.episodes) { data.episodes.map { it.season_number }.distinct().sorted() }
    val nextEpisode = remember(data.episodes, data.progressByEpisode) {
        val refs = data.episodes.map {
            EpisodeRef(it.id, it.season_number.toInt(), it.episode_number.toInt(), it.video_id)
        }
        val pivotId = resolveNextEpisodePivot(refs, data.progressByEpisode)?.episodeId
        data.episodes.firstOrNull { it.id == pivotId } ?: data.episodes.firstOrNull()
    }
    var selectedSeason by remember(titleId, seasons, nextEpisode) {
        mutableStateOf(nextEpisode?.season_number ?: seasons.firstOrNull() ?: 1L)
    }
    val seasonEpisodes = remember(data.episodes, selectedSeason) {
        data.episodes.filter { it.season_number == selectedSeason }
    }
    val episodeRowState = rememberLazyListState()
    LaunchedEffect(selectedSeason, seasonEpisodes, nextEpisode?.id) {
        val idx = seasonEpisodes.indexOfFirst { it.id == nextEpisode?.id }
        if (idx > 0) episodeRowState.scrollToItem(idx)
    }

    fun rotateSmartDownloads(activeEpisodeId: String) {
        val refs = data.episodes.map {
            EpisodeRef(it.id, it.season_number.toInt(), it.episode_number.toInt(), it.video_id)
        }
        val downloaded = downloadProgress.keys.toSet()
        val tracked = platform.isSeriesTracked(titleId)
        val plan = smartDownloadPlan(refs, activeEpisodeId, downloaded)
        plan.toDeleteVideoIds.forEach { platform.removeDownload(it) }
        val toDownload = if (plan.toDownload.isNotEmpty()) {
            plan.toDownload
        } else if (tracked) {
            val sorted = refs.sortedWith(compareBy<EpisodeRef>({ it.seasonNumber }, { it.episodeNumber }))
            val idx = sorted.indexOfFirst { it.episodeId == activeEpisodeId }.coerceAtLeast(0)
            sorted.drop(idx).filter { it.videoId != null && it.videoId !in downloaded }.take(5)
        } else {
            emptyList()
        }
        toDownload.forEach { ep ->
            ep.videoId?.let { platform.enqueueDownload(it, "$titleName S${ep.seasonNumber}E${ep.episodeNumber}") }
        }
    }

    fun updatePreference(watchlisted: Boolean = data.watchlisted, rating: Int? = data.rating) {
        data = data.copy(watchlisted = watchlisted, rating = rating)
        scope.launch {
            runCatching {
                platform.withApi { api ->
                    api.progress.putTitlePreference(
                        titleId,
                        PutTitlePreferenceInputBody(
                            watchlisted = watchlisted,
                            watched = false,
                            rating = rating,
                        ),
                    )
                }
            }
        }
    }

    val trailerSearchUrl = remember(titleName) {
        val q = titleName.trim().replace(" ", "+")
        "https://www.youtube.com/results?search_query=$q+official+trailer"
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val horizontalPad = if (maxWidth >= 840.dp) 28.dp else 16.dp
        val heroHeight = if (maxWidth >= 840.dp) 360.dp else 280.dp
        val posterWidth = if (maxWidth >= 840.dp) 152.dp else 124.dp

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item {
                Box(modifier = Modifier.fillMaxWidth().height(heroHeight)) {
                    val url = backdrop?.let { tmdbArtworkUrl(it, "w1280") }
                    if (url != null) {
                        AsyncImage(
                            model = url,
                            contentDescription = titleName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    Box(
                        modifier = Modifier.fillMaxSize().background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.Black.copy(alpha = 0.25f),
                                    MaterialTheme.colorScheme.background,
                                ),
                            ),
                        ),
                    )
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .padding(horizontal = horizontalPad, vertical = 18.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.45f)),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                            tint = Color.White,
                        )
                    }
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(horizontal = horizontalPad, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = titleName,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.ExtraBold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val playVideoId = nextEpisode?.video_id ?: data.movieVideoId
                            Button(
                                enabled = playVideoId != null,
                                onClick = {
                                    playVideoId?.let { vid ->
                                        nextEpisode?.let { rotateSmartDownloads(it.id) }
                                        val epSub = nextEpisode?.let { "S${it.season_number} E${it.episode_number}" }
                                        platform.play(PlaybackRequest(titleId, nextEpisode?.id, vid, titleName, epSub))
                                    }
                                },
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(if (data.progressByEpisode.isNotEmpty()) "Continue watching" else "Watch now")
                            }
                            OutlinedButton(onClick = { updatePreference(watchlisted = !data.watchlisted) }) {
                                val wlIcon = if (data.watchlisted) {
                                    Icons.Rounded.BookmarkAdded
                                } else {
                                    Icons.Outlined.BookmarkAdd
                                }
                                Icon(imageVector = wlIcon, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(if (data.watchlisted) "Watchlisted" else "Watchlist")
                            }
                            OutlinedButton(onClick = { platform.openExternalUrl(trailerSearchUrl) }) {
                                Icon(Icons.Outlined.Movie, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Trailer")
                            }
                            OutlinedButton(onClick = {
                                if (data.episodes.isNotEmpty()) {
                                    platform.setSeriesTracked(titleId, true)
                                    val pivotIdx = data.episodes.indexOfFirst { it.id == nextEpisode?.id }
                                        .coerceAtLeast(0)
                                    data.episodes.drop(pivotIdx)
                                        .filter { it.video_id != null }
                                        .take(5)
                                        .forEach { ep ->
                                            ep.video_id?.let {
                                                platform.enqueueDownload(
                                                    it,
                                                    "$titleName S${ep.season_number}E${ep.episode_number}",
                                                )
                                            }
                                        }
                                } else {
                                    data.movieVideoId?.let { platform.enqueueDownload(it, titleName) }
                                }
                            }) {
                                Icon(Icons.Outlined.Download, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Download")
                            }
                            IconButton(onClick = { updatePreference(rating = if (data.rating == 1) null else 1) }) {
                                Icon(
                                    imageVector = if (data.rating ==
                                        1
                                    ) {
                                        Icons.Rounded.ThumbUp
                                    } else {
                                        Icons.Outlined.ThumbUp
                                    },
                                    contentDescription = "Like",
                                )
                            }
                            IconButton(onClick = { updatePreference(rating = if (data.rating == -1) null else -1) }) {
                                Icon(
                                    imageVector = if (data.rating ==
                                        -1
                                    ) {
                                        Icons.Rounded.ThumbDown
                                    } else {
                                        Icons.Outlined.ThumbDown
                                    },
                                    contentDescription = "Dislike",
                                )
                            }
                        }
                    }
                }
            }

            val overview = data.detail?.overview?.resolve(language).orEmpty()
            if (overview.isNotBlank()) {
                item {
                    Text(
                        text = overview,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = horizontalPad),
                    )
                }
            }

            if (seasons.isNotEmpty()) {
                item {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = horizontalPad),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(seasons) { s ->
                            FilterChip(
                                selected = selectedSeason == s,
                                onClick = { selectedSeason = s },
                                label = { Text("Season $s") },
                            )
                        }
                    }
                }
                item {
                    LazyRow(
                        state = episodeRowState,
                        contentPadding = PaddingValues(horizontal = horizontalPad),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        items(seasonEpisodes, key = { it.id }) { ep ->
                            val prog = data.progressByEpisode[ep.id]
                            val dl = ep.video_id?.let { downloadProgress[it] }
                            SharedEpisodeCard(
                                ep = ep,
                                lang = language,
                                progressFraction = (prog?.positionSeconds ?: 0.0).toFloat(),
                                watched = prog?.watched == true,
                                downloadFraction = dl,
                                onPlay = {
                                    ep.video_id?.let { vid ->
                                        rotateSmartDownloads(ep.id)
                                        platform.play(
                                            PlaybackRequest(
                                                titleId = titleId,
                                                episodeId = ep.id,
                                                videoId = vid,
                                                title = titleName,
                                                subtitle = "S${ep.season_number} E${ep.episode_number}",
                                            ),
                                        )
                                    }
                                },
                                onToggleDownload = {
                                    ep.video_id?.let { vid ->
                                        if (dl != null) {
                                            platform.removeDownload(vid)
                                        } else {
                                            platform.setSeriesTracked(titleId, true)
                                            platform.enqueueDownload(
                                                vid,
                                                "$titleName S${ep.season_number}E${ep.episode_number}",
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            if (data.recommendations.isNotEmpty()) {
                item {
                    Box(modifier = Modifier.padding(horizontal = horizontalPad)) {
                        CatalogShelf(
                            title = "More like this",
                            items = data.recommendations,
                            posterWidth = posterWidth,
                            onSelect = { item ->
                                scope.launch {
                                    val importKind = when (item.kind) {
                                        CatalogItemDTO.Kind.MOVIE -> ImportTMDBInputBody.Kind.MOVIE
                                        CatalogItemDTO.Kind.SHOW -> ImportTMDBInputBody.Kind.SHOW
                                    }
                                    val imported = runCatching {
                                        platform.withApi {
                                            it.catalog.importTMDBTitle(
                                                ImportTMDBInputBody(kind = importKind, tmdbId = item.tmdbId),
                                            ).body()
                                        }
                                    }.getOrNull()
                                    if (imported != null) onOpenTitle(imported.titleId)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SharedEpisodeCard(
    ep: SelectShowEpisodes,
    lang: String,
    progressFraction: Float,
    watched: Boolean,
    downloadFraction: Float?,
    onPlay: () -> Unit,
    onToggleDownload: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val stillUrl = ep.still?.let { tmdbArtworkUrl(it, "w500") }
    Column(
        modifier = Modifier
            .width(248.dp)
            .clip(shape)
            .clickable(enabled = ep.video_id != null, onClick = onPlay)
            .padding(bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(0.75.dp, Color.White.copy(alpha = 0.14f), shape),
        ) {
            if (stillUrl != null) {
                AsyncImage(
                    model = stillUrl,
                    contentDescription = ep.name.resolve(lang),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (watched) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "Watched",
                    tint = Color.White,
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp).size(20.dp),
                )
            }
            if (ep.video_id != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable(onClick = onToggleDownload),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        downloadFraction == null -> {
                            Icon(
                                Icons.Outlined.Download,
                                contentDescription = "Download",
                                tint = Color.White,
                                modifier = Modifier.size(18.dp),
                            )
                        }

                        downloadFraction >= 1f -> {
                            Icon(
                                Icons.Rounded.DownloadDone,
                                contentDescription = "Downloaded",
                                tint = Color.White,
                                modifier = Modifier.size(18.dp),
                            )
                        }

                        else -> {
                            CircularProgressIndicator(
                                progress = { downloadFraction.coerceIn(0f, 1f) },
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = Color.White,
                            )
                        }
                    }
                }
            }
            if (progressFraction > 0f && !watched) {
                LinearProgressIndicator(
                    progress = { progressFraction },
                    modifier = Modifier.fillMaxWidth().height(3.dp).align(Alignment.BottomCenter),
                )
            }
        }
        val epName = ep.name.resolve(lang).ifBlank { "Episode ${ep.episode_number}" }
        Text(
            text = "${ep.episode_number}. $epName",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            minLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
