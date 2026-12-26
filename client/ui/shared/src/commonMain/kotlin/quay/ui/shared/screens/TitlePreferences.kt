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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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

/** Back can close the page while a second choice still waits for the first PUT. The profile owns those writes. */
@Suppress("CompositionLocalAllowlist")
val LocalTitlePreferenceScope = staticCompositionLocalOf<CoroutineScope?> { null }

/** A title page shows the latest choice immediately, even while the server is accepting an earlier one. */
@Stable
class TitlePreferenceState internal constructor(
    private val titleId: String,
    initial: TitlePreference?,
    private val scope: CoroutineScope,
    private val writer: TitlePreferenceWriter,
) {
    private var synced = initial
    private var shown by mutableStateOf(initial ?: TitlePreference())
    private var pending = 0

    val watchlisted get() = shown.watchlisted
    val watched get() = shown.watched
    val liked get() = shown.rating == LIKED
    val disliked get() = shown.rating == DISLIKED

    fun toggleWatchlisted() = save(shown.copy(watchlisted = !watchlisted))

    fun toggleWatched() = save(shown.copy(watched = !watched))

    fun toggleLiked() = save(shown.copy(rating = if (liked) null else LIKED))

    fun toggleDisliked() = save(shown.copy(rating = if (disliked) null else DISLIKED))

    private fun save(next: TitlePreference) {
        if (synced == null) return
        shown = next
        pending++
        scope.launch {
            writer.update(titleId, synced = { synced }) { next }
            pending--
            refresh()
        }
    }

    internal fun reconcile(value: TitlePreference) {
        synced = value
        writer.reconcile(mapOf(titleId to value))
        refresh()
    }

    private fun refresh() {
        if (pending == 0) shown = writer.current(titleId, synced) ?: TitlePreference()
    }
}

/** The [TitlePreferenceState] of [titleId], starting from what is [synced]. */
@Composable
fun rememberTitlePreferenceState(
    titleId: String,
    synced: TitlePreference?,
    platform: QuayPlatformBridge,
): TitlePreferenceState {
    val scope = LocalTitlePreferenceScope.current ?: rememberCoroutineScope()
    val state = remember(titleId, platform, scope) {
        val writer = TitlePreferenceWriter { id, preference -> saveTitlePreference(platform, id, preference) }
        TitlePreferenceState(titleId, synced, scope, writer)
    }
    LaunchedEffect(state, synced) { synced?.let { state.reconcile(it) } }
    return state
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
