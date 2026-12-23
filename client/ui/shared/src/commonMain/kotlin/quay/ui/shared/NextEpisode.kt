package quay.ui.shared

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.db.SelectShowEpisodes
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.player_next_episode
import quay.ui.resources.player_watch_credits
import quay.ui.shared.screens.episodeCode
import quay.ui.shared.screens.tmdbLanguageTag

/** When the button for the next episode shows, how long it counts down, and when the next episode starts loading. */
object NextEpisodeTiming {
    /** How long the button counts down before the next episode starts. */
    const val COUNTDOWN_MS: Long = 5_000

    /** How long before the credits the next episode starts loading, so it can start at once. */
    const val PRELOAD_LEAD_MS: Long = 30_000

    /** Without an outro marker, the credits are taken to be this long. */
    const val FALLBACK_CREDITS_MS: Long = 20_000

    /** Shorter videos get no fallback: a short clip would offer the next one too soon. */
    const val FALLBACK_MIN_DURATION_MS: Long = 5 * 60_000

    /**
     * Where the credits of a video [durationMs] long begin: at its outro marker ([outroStartMs]), else
     * [FALLBACK_CREDITS_MS] before its end; null while the length is unknown or too short for a guess.
     */
    fun creditsStart(outroStartMs: Long?, durationMs: Long): Long? = when {
        durationMs <= 0 -> null
        outroStartMs != null && outroStartMs in 0 until durationMs -> outroStartMs
        durationMs >= FALLBACK_MIN_DURATION_MS -> durationMs - FALLBACK_CREDITS_MS
        else -> null
    }
}

/**
 * The episode after [request]'s in its show's order that has a video to play, as a request for the player; null for a
 * film, a trailer or the last episode there is.
 */
suspend fun resolveFollowingEpisode(
    store: ProfileSyncStore,
    request: PlaybackRequest,
    language: String,
): PlaybackRequest? {
    val episodeId = request.episodeId ?: return null
    if (request.trailer) return null
    return withContext(IoDispatcher) {
        val episodes = runCatching {
            store.session.database.titlesQueries.selectShowEpisodes(request.titleId).awaitAsList()
        }.getOrElse {
            if (it is CancellationException) throw it
            return@withContext null
        }
        followingEpisode(episodes, episodeId)?.let { next ->
            PlaybackRequest(
                titleId = request.titleId,
                episodeId = next.id,
                videoId = next.video_id ?: return@let null,
                title = request.title,
                subtitle = episodeLine(next, language),
            )
        }
    }
}

/** The first episode after [episodeId] in [episodes] (in show order) that has a video; null when none follows. */
internal fun followingEpisode(episodes: List<SelectShowEpisodes>, episodeId: String): SelectShowEpisodes? {
    val index = episodes.indexOfFirst { it.id == episodeId }
    if (index < 0) return null
    return episodes.drop(index + 1).firstOrNull { it.video_id != null }
}

private fun episodeLine(episode: SelectShowEpisodes, language: String): String? {
    val code = episodeCode(episode.season_number, episode.episode_number)
    val name = episode.name.resolve(language).takeIf { it.isNotBlank() }
    return listOfNotNull(code, name).joinToString(" · ").ifEmpty { null }
}

/**
 * The next episode as the player offers it in a video's credits: [next], once known; whether its button shows
 * ([visible]), how far its countdown has run ([progress], 0 to 1), and whether the next episode should load now
 * ([preload]). With the profile's [autoplay] off the button only waits to be pressed. [rememberNextEpisode] keeps it.
 */
@Stable
class NextEpisodeState internal constructor(private val positionMs: () -> Long, private val durationMs: () -> Long) {
    var next by mutableStateOf<PlaybackRequest?>(null)
        internal set
    internal var outroStartMs by mutableStateOf<Long?>(null)
    internal var enabled by mutableStateOf(false)

    /** Whether the profile lets the next episode start by itself; null until its setting is read. */
    var autoplay by mutableStateOf<Boolean?>(null)
        internal set

    /** The last [autoplay] chosen here is not saved to the profile, so it holds only until the app restarts. */
    var autoplayUnsaved by mutableStateOf(false)
        internal set
    internal var chooseAutoplay: (Boolean) -> Unit = {}
    internal var advance: (PlaybackRequest) -> Boolean = { false }
    private var dismissed by mutableStateOf(false)
    private var advanced by mutableStateOf(false)
    private val countdown = Animatable(0f)

    private val creditsStart by derivedStateOf { NextEpisodeTiming.creditsStart(outroStartMs, durationMs()) }
    internal val inCredits by derivedStateOf { creditsStart?.let { positionMs() >= it } == true }

    val visible: Boolean by derivedStateOf { enabled && next != null && inCredits && !dismissed && !advanced }
    val progress: Float get() = countdown.value
    val preload: Boolean by derivedStateOf {
        val start = creditsStart
        enabled && next != null && start != null && positionMs() >= start - NextEpisodeTiming.PRELOAD_LEAD_MS
    }

    /** Stays in the credits: the button goes until playback leaves them and comes back. */
    fun dismiss() {
        dismissed = true
    }

    /** Starts the next episode once its player accepts the handoff. */
    fun play() {
        val following = next ?: return
        if (!visible) return
        advanced = advance(following)
    }

    /** Lets the next episode start by itself, or not, on all the profile's devices. */
    fun setAutoplay(enabled: Boolean) = chooseAutoplay(enabled)

    /** Playback left the credits: they offer the next episode again when they come round. */
    internal fun leftCredits() {
        dismissed = false
    }

    /**
     * Runs the countdown while it shows and [counting], from where it stood, and plays the next episode at its end;
     * without [autoplay] there is none.
     */
    internal suspend fun count(counting: Boolean) {
        if (!visible || autoplay != true) {
            countdown.snapTo(0f)
            return
        }
        if (!counting) return
        val left = ((1f - countdown.value) * NextEpisodeTiming.COUNTDOWN_MS).toInt()
        countdown.animateTo(1f, tween(left, easing = LinearEasing))
        play()
        if (!advanced) countdown.snapTo(0f)
    }
}

/**
 * Offers the episode after [request]'s once its credits begin ([NextEpisodeTiming.creditsStart], from the outro at
 * [outroStartMs]): the button shows and counts down [NextEpisodeTiming.COUNTDOWN_MS] while [counting] (playing, or at
 * the end), holding while paused, then [advance]s to it. With the profile's autoplay off ([NextEpisodeState.autoplay])
 * it shows without counting down. Leaving the credits puts the button away and resets its countdown.
 * [NextEpisodeTiming.PRELOAD_LEAD_MS] before the credits, [NextEpisodeState.preload] says to load the next episode.
 * Nothing shows while not [enabled] (e.g. while the video plays somewhere else). [advance] returns true once the
 * player accepts the handoff.
 */
@Composable
fun rememberNextEpisode(
    store: ProfileSyncStore,
    request: PlaybackRequest,
    outroStartMs: Long?,
    positionMs: () -> Long,
    durationMs: () -> Long,
    counting: Boolean,
    enabled: Boolean,
    advance: (PlaybackRequest) -> Boolean,
): NextEpisodeState {
    val language = tmdbLanguageTag()
    val state = remember(request) { NextEpisodeState(positionMs, durationMs) }
    val scope = rememberCoroutineScope()
    SideEffect {
        state.outroStartMs = outroStartMs
        state.enabled = enabled
        state.advance = advance
        state.chooseAutoplay = { on ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) { state.autoplayUnsaved = !store.autoplayNext.set(on) }
        }
    }
    LaunchedEffect(state, store) { store.autoplayNext.enabled.collect { state.autoplay = it } }
    LaunchedEffect(state, store, language) { state.next = resolveFollowingEpisode(store, request, language) }
    LaunchedEffect(state) { snapshotFlow { state.inCredits }.collect { if (!it) state.leftCredits() } }
    LaunchedEffect(state, state.visible, state.autoplay, counting) { state.count(counting) }
    return state
}

/** Where [videoId]'s outro begins, in milliseconds, as synced; null without one. */
@Composable
fun rememberOutroStartMs(store: ProfileSyncStore, videoId: String): Long? {
    val outro = remember(store, videoId) {
        store.session.database.markersQueries.selectOutro(videoId)
            .asFlow()
            .mapToOneOrNull(IoDispatcher)
            .map { marker -> marker?.let { (it.start_seconds * MILLIS).toLong() } }
    }
    return outro.collectAsState(null).value
}

private const val MILLIS = 1_000

/**
 * The next episode's button and, before it, one to stay for the credits. The button fills from its start as any
 * countdown runs ([NextEpisodeState.progress]), on [container] in [fill]; its label and the other button are in [ink].
 * [glass] draws the surface behind both (a player's blur, say) under [container].
 */
@Composable
fun NextEpisodeButtons(
    state: NextEpisodeState,
    container: Color,
    fill: Color,
    ink: Color,
    modifier: Modifier = Modifier,
    playModifier: Modifier = Modifier,
    glass: @Composable Modifier.() -> Modifier = { this },
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.height(NextButtonHeight).clip(CircleShape).glass().background(container)
                .clickable(role = Role.Button, onClick = state::dismiss)
                .padding(horizontal = 18.dp)
                .testTag(WATCH_CREDITS_TAG),
            contentAlignment = Alignment.Center,
        ) {
            Text(quayString(Res.string.player_watch_credits), color = ink, style = MaterialTheme.typography.labelLarge)
        }
        val label = quayString(Res.string.player_next_episode)
        Row(
            playModifier.height(NextButtonHeight).clip(CircleShape).glass().background(container)
                .drawBehind { drawRect(fill, size = Size(size.width * state.progress, size.height)) }
                .clickable(role = Role.Button, onClick = state::play)
                .semantics { contentDescription = listOfNotNull(label, state.next?.subtitle).joinToString(", ") }
                .padding(start = 14.dp, end = 20.dp)
                .testTag(NEXT_EPISODE_TAG),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Rounded.SkipNext, contentDescription = null, tint = ink)
            Text(label, color = ink, style = MaterialTheme.typography.labelLarge)
        }
    }
}

private val NextButtonHeight = 44.dp
const val NEXT_EPISODE_TAG = "next-episode"
const val WATCH_CREDITS_TAG = "watch-credits"
