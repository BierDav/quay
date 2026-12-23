package quay.ui.shared.screens

import quay.data.model.TitleId
import quay.data.model.ShowEpisode
import quay.data.db.WatchProgress
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import quay.api.generated.models.HeroItemDTO
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.duration_time_left
import quay.ui.resources.hero_episode_code
import quay.ui.resources.hero_start_watching
import quay.ui.resources.title_continue_watching
import kotlin.math.roundToInt

/**
 * What a featured title's watch button offers: to continue it once the profile has started it, otherwise to start
 * it. Below that it names the episode a show plays ([season], [episode]), the time left in a movie under way
 * ([remainingMinutes]), or a movie's [runtimeMinutes].
 */
@Immutable
internal data class HeroWatch(
    val started: Boolean,
    val season: Int? = null,
    val episode: Int? = null,
    val remainingMinutes: Int? = null,
    val runtimeMinutes: Int? = null,
)

/**
 * The [HeroWatch] of a show (from its [episodes]) or a movie, from the profile's [progress] on it. A show plays the
 * episode the title page and Continue watching resume at ([resolveNextEpisode]).
 */
internal fun heroWatch(
    show: Boolean,
    episodes: List<ShowEpisode>,
    progress: List<WatchProgress>,
    runtimeMinutes: Int?,
): HeroWatch {
    if (show) {
        val episodeProgress = progress.mapNotNull { row -> row.episodeId?.let { it to row } }.toMap()
        val next = resolveNextEpisode(episodes, episodeProgress)
        val started = episodeProgress.values.any { it.watched || it.positionSeconds > 0.0 }
        return HeroWatch(started, next?.seasonNumber, next?.episodeNumber)
    }
    val row = progress.firstOrNull { it.episodeId == null }
    if (row == null || row.watched || row.positionSeconds <= 0.0) {
        return HeroWatch(started = false, runtimeMinutes = runtimeMinutes)
    }
    val duration = row.durationSeconds?.takeIf { it > 0.0 } ?: runtimeMinutes?.times(60.0)
    val remaining = duration?.let { ((it - row.positionSeconds) / 60.0).roundToInt().coerceAtLeast(1) }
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
            val id = TitleId(titleId)
            combine(
                db.watch { titles().watchEpisodes(id) },
                db.watch { progress().watchTitle(store.profileId, id) },
                db.watch { titles().detail(id) },
            ) { episodes, progress, title ->
                heroWatch(show, episodes, progress, title?.runtimeMinutes)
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
        season != null && episode != null -> quayString(Res.string.hero_episode_code, season, episode)
        remaining != null -> quayString(Res.string.duration_time_left, formatDuration(remaining))
        runtime != null && runtime > 0 -> formatDuration(runtime)
        else -> ""
    }
    return label to detail
}
