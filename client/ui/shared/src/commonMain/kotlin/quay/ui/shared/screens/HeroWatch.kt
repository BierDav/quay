package quay.ui.shared.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import quay.api.generated.models.HeroItemDTO
import quay.data.db.SelectForTitle
import quay.data.db.SelectShowEpisodes
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.duration_time_left
import quay.ui.resources.hero_episode_code
import quay.ui.resources.hero_start_watching
import quay.ui.resources.title_continue_watching
import quay.ui.shared.IoDispatcher
import kotlin.math.roundToInt

/**
 * What a featured title's watch button offers: to continue it once the profile has started it, otherwise to start
 * it. Below that it names the episode a show plays ([season], [episode]), the time left in a movie under way
 * ([remainingMinutes]), or a movie's [runtimeMinutes].
 */
@Immutable
internal data class HeroWatch(
    val started: Boolean,
    val season: Long? = null,
    val episode: Long? = null,
    val remainingMinutes: Int? = null,
    val runtimeMinutes: Int? = null,
)

/**
 * The [HeroWatch] of a show (from its [episodes]) or a movie, from the profile's [progress] on it. A show plays the
 * episode the title page and Continue watching resume at ([resolveNextEpisode]).
 */
internal fun heroWatch(
    show: Boolean,
    episodes: List<SelectShowEpisodes>,
    progress: List<SelectForTitle>,
    runtimeMinutes: Int?,
): HeroWatch {
    if (show) {
        val episodeProgress = progress.mapNotNull { row -> row.episode_id?.let { it to row } }.toMap()
        val next = resolveNextEpisode(episodes, episodeProgress)
        val started = episodeProgress.values.any { it.watched || it.position_seconds > 0.0 }
        return HeroWatch(started, next?.season_number, next?.episode_number)
    }
    val row = progress.firstOrNull { it.episode_id == null }
    if (row == null || row.watched || row.position_seconds <= 0.0) {
        return HeroWatch(started = false, runtimeMinutes = runtimeMinutes)
    }
    val duration = row.duration_seconds?.takeIf { it > 0.0 } ?: runtimeMinutes?.times(60.0)
    val remaining = duration?.let { ((it - row.position_seconds) / 60.0).roundToInt().coerceAtLeast(1) }
    return HeroWatch(started = true, remainingMinutes = remaining, runtimeMinutes = runtimeMinutes)
}

/** Observes the [HeroWatch] of a library [item]; null for titles outside the library or without a [store]. */
@Composable
internal fun rememberHeroWatch(store: ProfileSyncStore?, item: HeroItemDTO): HeroWatch? {
    val titleId = item.titleId
    val show = item.kind == HeroItemDTO.Kind.SHOW
    val flow = remember(store, titleId, show) {
        if (store == null || titleId == null) {
            flowOf(null)
        } else {
            val db = store.session.database
            combine(
                db.titlesQueries.selectShowEpisodes(titleId).asFlow().mapToList(IoDispatcher),
                db.progressQueries.selectForTitle(store.profileId.value, titleId).asFlow().mapToList(IoDispatcher),
                db.titlesQueries.selectById(titleId).asFlow().mapToOneOrNull(IoDispatcher),
            ) { episodes, progress, title ->
                heroWatch(show, episodes, progress, title?.runtime_minutes?.toInt())
            }
        }
    }
    val watch by flow.collectAsStateWithLifecycle(initialValue = null)
    return watch
}

/** The watch button's two lines for [watch]: "Continue watching" or "Start watching", and what it plays. */
@Composable
internal fun heroWatchLines(watch: HeroWatch?): Pair<String, String> {
    val label = quayString(
        if (watch?.started == true) Res.string.title_continue_watching else Res.string.hero_start_watching,
    )
    val season = watch?.season
    val episode = watch?.episode
    val remaining = watch?.remainingMinutes
    val runtime = watch?.runtimeMinutes
    val detail = when {
        season != null && episode != null -> quayString(Res.string.hero_episode_code, season.toInt(), episode.toInt())
        remaining != null -> quayString(Res.string.duration_time_left, formatDuration(remaining))
        runtime != null && runtime > 0 -> formatDuration(runtime)
        else -> ""
    }
    return label to detail
}
