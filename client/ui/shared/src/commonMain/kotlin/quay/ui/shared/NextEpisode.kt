package quay.ui.shared

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.model.EpisodeId
import quay.data.model.ShowEpisode
import quay.data.model.TitleId
import quay.data.sync.ProfileSyncStore
import quay.telemetry.Usage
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
    val episodes = runCatching {
        store.session.database.read { titles().episodes(TitleId(request.titleId)) }
    }.getOrElse {
        if (it is CancellationException) throw it
        return null
    }
    return followingEpisode(episodes, EpisodeId(episodeId))?.let { next ->
        PlaybackRequest(
            titleId = request.titleId,
            episodeId = next.id.value,
            videoId = next.videoId?.value ?: return@let null,
            title = request.title,
            subtitle = episodeLine(next, language),
        )
    }
}

/** The first episode after [episodeId] in [episodes] (in show order) that has a video; null when none follows. */
internal fun followingEpisode(episodes: List<ShowEpisode>, episodeId: EpisodeId): ShowEpisode? {
    val index = episodes.indexOfFirst { it.id == episodeId }
    if (index < 0) return null
    return episodes.drop(index + 1).firstOrNull { it.videoId != null }
}

private fun episodeLine(episode: ShowEpisode, language: String): String? {
    val code = episodeCode(episode.seasonNumber, episode.episodeNumber)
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
    private var advanced by mutableStateOf(false)
    private val countdown = Animatable(0f)

    /** Where the credits start; null while the video's length is unknown or it is too short to have any. */
    val creditsStartMs: Long? by derivedStateOf { NextEpisodeTiming.creditsStart(outroStartMs, durationMs()) }
    internal val inCredits by derivedStateOf { creditsStartMs?.let { positionMs() >= it } == true }

    val visible: Boolean by derivedStateOf { enabled && next != null && inCredits && !advanced }
    val progress: Float get() = countdown.value
    val preload: Boolean by derivedStateOf {
        val start = creditsStartMs
        enabled && next != null && start != null && positionMs() >= start - NextEpisodeTiming.PRELOAD_LEAD_MS
    }

    /** Starts the next episode once its player accepts the handoff. */
    fun play() = start("pressed")

    private fun start(how: String) {
        val following = next ?: return
        if (!visible) return
        advanced = advance(following)
        if (!advanced) return
        val attributes = mapOf(
            "action" to "next_episode",
            "detail" to how,
            "title.id" to following.titleId,
            "video.id" to following.videoId,
        )
        Usage.happened("usage.player", attributes)
    }

    /** Lets the next episode start by itself, or not, on all the profile's devices. */
    fun setAutoplay(enabled: Boolean) = chooseAutoplay(enabled)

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
        start("automatic")
        if (!advanced) countdown.snapTo(0f)
    }
}

/**
 * Offers the episode after [request]'s once its credits begin ([NextEpisodeTiming.creditsStart], from the outro at
 * [outroStartMs]): it is there to press ([NextEpisodeState.visible]) and counts down [NextEpisodeTiming.COUNTDOWN_MS]
 * while [counting] (playing, or at the end), holding while paused, then [advance]s to it. With the profile's autoplay
 * off ([NextEpisodeState.autoplay]) it shows without counting down. Leaving the credits puts the button away and resets
 * its countdown. [NextEpisodeTiming.PRELOAD_LEAD_MS] before the credits, [NextEpisodeState.preload] says to load the
 * next episode. Nothing shows while not [enabled] (e.g. while the video plays somewhere else). [advance] returns true
 * once the player accepts the handoff.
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
            Usage.feature("autoplay", if (on) "on" else "off")
            scope.launch(start = CoroutineStart.UNDISPATCHED) { state.autoplayUnsaved = !store.autoplayNext.set(on) }
        }
    }
    LaunchedEffect(state, store) { store.autoplayNext.enabled.collect { state.autoplay = it } }
    LaunchedEffect(state, store, language) { state.next = resolveFollowingEpisode(store, request, language) }
    LaunchedEffect(state, state.visible, state.autoplay, counting) { state.count(counting) }
    return state
}
