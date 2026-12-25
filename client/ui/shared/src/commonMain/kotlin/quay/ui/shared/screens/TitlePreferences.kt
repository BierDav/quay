package quay.ui.shared.screens

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.coroutines.launch
import quay.data.db.TitlePreferenceEntity
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.card_mark_watched
import quay.ui.resources.title_dislike
import quay.ui.resources.title_disliked
import quay.ui.resources.title_like
import quay.ui.resources.title_liked
import quay.ui.resources.title_watched
import quay.ui.resources.title_watchlist
import quay.ui.resources.title_watchlisted
import quay.ui.shared.QuayPlatformBridge

private const val LIKED = 1
private const val DISLIKED = -1

/**
 * What the profile set for the title of a page: on its watchlist, watched, liked or disliked. A change shows at once
 * and is saved together with the rest, which the server replaces as a whole; what sync brings back later wins.
 */
@Stable
class TitlePreferenceState internal constructor(
    watchlisted: MutableState<Boolean>,
    watched: MutableState<Boolean>,
    rating: MutableState<Int?>,
    private val save: (TitlePreference) -> Unit,
) {
    var watchlisted by watchlisted
        private set
    var watched by watched
        private set
    private var rating by rating
    val liked get() = rating == LIKED
    val disliked get() = rating == DISLIKED

    fun toggleWatchlisted() {
        watchlisted = !watchlisted
        save()
    }

    fun toggleWatched() {
        watched = !watched
        save()
    }

    fun toggleLiked() = rate(if (liked) null else LIKED)

    fun toggleDisliked() = rate(if (disliked) null else DISLIKED)

    private fun rate(value: Int?) {
        rating = value
        save()
    }

    private fun save() = save(TitlePreference(watchlisted, watched, rating))
}

/** The [TitlePreferenceState] of [titleId], starting from what is [synced]. */
@Composable
fun rememberTitlePreferenceState(
    titleId: String,
    synced: TitlePreferenceEntity?,
    platform: QuayPlatformBridge,
): TitlePreferenceState {
    val scope = rememberCoroutineScope()
    val watchlisted = synced?.watchlisted == true
    val watched = synced?.watched == true
    val rating = synced?.rating?.toInt()
    val shownWatchlisted = remember(titleId, watchlisted) { mutableStateOf(watchlisted) }
    val shownWatched = remember(titleId, watched) { mutableStateOf(watched) }
    val shownRating = remember(titleId, rating) { mutableStateOf(rating) }
    return remember(platform, shownWatchlisted, shownWatched, shownRating) {
        TitlePreferenceState(shownWatchlisted, shownWatched, shownRating) {
            scope.launch { saveTitlePreference(platform, titleId, it) }
        }
    }
}

/** A button that shows one of the title's preferences and changes it; [on] while it is set. */
@Immutable
class TitlePreferenceButton(val icon: ImageVector, val label: String, val on: Boolean, val onClick: () -> Unit)

@Composable
fun TitlePreferenceState.watchlistButton(): TitlePreferenceButton = TitlePreferenceButton(
    icon = if (watchlisted) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
    label = quayString(if (watchlisted) Res.string.title_watchlisted else Res.string.title_watchlist),
    on = watchlisted,
    onClick = ::toggleWatchlisted,
)

@Composable
fun TitlePreferenceState.likeButton(): TitlePreferenceButton = TitlePreferenceButton(
    icon = if (liked) Icons.Rounded.ThumbUp else Icons.Outlined.ThumbUp,
    label = quayString(if (liked) Res.string.title_liked else Res.string.title_like),
    on = liked,
    onClick = ::toggleLiked,
)

@Composable
fun TitlePreferenceState.dislikeButton(): TitlePreferenceButton = TitlePreferenceButton(
    icon = if (disliked) Icons.Rounded.ThumbDown else Icons.Outlined.ThumbDown,
    label = quayString(if (disliked) Res.string.title_disliked else Res.string.title_dislike),
    on = disliked,
    onClick = ::toggleDisliked,
)

@Composable
fun TitlePreferenceState.watchedButton(): TitlePreferenceButton = TitlePreferenceButton(
    icon = if (watched) Icons.Rounded.CheckCircle else Icons.Outlined.CheckCircle,
    label = quayString(if (watched) Res.string.title_watched else Res.string.card_mark_watched),
    on = watched,
    onClick = ::toggleWatched,
)
