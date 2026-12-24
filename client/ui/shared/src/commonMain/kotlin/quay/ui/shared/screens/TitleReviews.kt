package quay.ui.shared.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.ensureActive
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import quay.api.generated.models.TitleReviewDTO
import quay.ui.i18n.LocalQuayLanguage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.action_retry
import quay.ui.resources.reviews_failed
import quay.ui.resources.reviews_none
import quay.ui.resources.reviews_rating
import quay.ui.resources.reviews_source
import quay.ui.resources.reviews_spoilers
import quay.ui.resources.reviews_title
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.gutters
import quay.ui.shared.tv.tvRememberFocus

/** How far a title's reviews have loaded. */
sealed interface ReviewsState {
    data object Loading : ReviewsState

    /** [retrying] while asking again, so the button that did so stays, with a remote's focus on it. */
    data class Failed(val retrying: Boolean = false) : ReviewsState

    data class Loaded(val reviews: List<TitleReviewDTO>) : ReviewsState
}

/** What TMDB members wrote about a title. */
@Stable
class TitleReviews internal constructor(openId: MutableState<String?>) {
    /** The id of the review [OpenReview] shows in full; null for none. */
    var openId by openId

    var state: ReviewsState by mutableStateOf(ReviewsState.Loading)
        internal set

    internal var attempt by mutableIntStateOf(0)
        private set

    /** Asks the server again after it failed. */
    fun retry() {
        attempt++
    }
}

/** Loads [titleId]'s reviews on their own, so nothing else on its page waits for them or fails with them. */
@Composable
fun rememberTitleReviews(titleId: String, platform: QuayPlatformBridge): TitleReviews {
    val openId = rememberSaveable(titleId) { mutableStateOf<String?>(null) }
    val reviews = remember(titleId) { TitleReviews(openId) }
    val language = tmdbLanguageTag()
    LaunchedEffect(reviews, language, reviews.attempt) {
        val failed = reviews.state is ReviewsState.Failed
        reviews.state = if (failed) ReviewsState.Failed(retrying = true) else ReviewsState.Loading
        val loaded = runCatching {
            platform.withApi { api ->
                val response = api.catalog.listTitleReviews(titleId, lang = language)
                check(response.success) { "reviews failed with HTTP ${response.status}" }
                response.body().items
            }
        }
        // Left for another language meanwhile: that request says how it went.
        ensureActive()
        reviews.state = loaded.fold({ ReviewsState.Loaded(it) }, { ReviewsState.Failed() })
    }
    return reviews
}

internal const val REVIEW_CARD_TAG = "review-card"

/** How much of a review its card takes in: more than its lines hold, less than a page-long review's layout costs. */
private const val EXCERPT_CHARS = 400
private const val EXCERPT_LINES = 5
private val ReviewCardWidth = 280.dp
private val Whitespace = Regex("\\s+")

/**
 * A title page's reviews: a shelf of cards that each show the start of one and open it in full ([OpenReview]), so
 * even long ones take one row of the page. One quiet line stands in when there are none, or when they didn't load.
 */
@Composable
internal fun TitleReviewsSection(reviews: TitleReviews, modifier: Modifier = Modifier) {
    val state = reviews.state
    if (state is ReviewsState.Loading) {
        SkeletonShelf(ReviewCardWidth, aspectRatio = 1.5f, horizontalPadding = 20.dp, modifier, captions = false)
        return
    }
    val loaded = (state as? ReviewsState.Loaded)?.reviews.orEmpty()
    val retryFocus = remember { mutableStateOf(false) }
    // Retry goes once it brought the reviews. The first one takes over its focus, or a remote would lose its place.
    val focusFirst = remember(state) { retryFocus.value }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column {
            CategoryRowHeader(title = quayString(Res.string.reviews_title), horizontalPadding = 20.dp)
            Row(Modifier.padding(gutters(20.dp)), verticalAlignment = Alignment.CenterVertically) {
                val note = when {
                    loaded.isNotEmpty() -> Res.string.reviews_source
                    state is ReviewsState.Loaded -> Res.string.reviews_none
                    else -> Res.string.reviews_failed
                }
                Text(
                    quayString(note),
                    Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state is ReviewsState.Failed) {
                    TextButton(
                        onClick = reviews::retry,
                        modifier = Modifier.tvRememberFocus().onFocusChanged { retryFocus.value = it.hasFocus },
                    ) {
                        Text(quayString(Res.string.action_retry))
                    }
                    if (state.retrying) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
        }
        if (loaded.isNotEmpty()) ReviewShelf(loaded, focusFirst, onOpen = { reviews.openId = it })
    }
}

@Composable
private fun ReviewShelf(reviews: List<TitleReviewDTO>, focusFirst: Boolean, onOpen: (String) -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(first) {
        if (focusFirst) {
            // Wait for the row to lay the card out.
            withFrameNanos {}
            runCatching { first.requestFocus() }
        }
    }
    ShelfRow(contentPadding = gutters(20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        itemsIndexed(reviews, key = { _, review -> review.id }) { index, review ->
            Surface(
                onClick = { onOpen(review.id) },
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.width(ReviewCardWidth).testTag(REVIEW_CARD_TAG)
                    .then(if (index == 0) Modifier.focusRequester(first) else Modifier)
                    .tvRememberFocus(),
            ) {
                ReviewSummary(review, Modifier.padding(16.dp))
            }
        }
    }
}

/**
 * What a card shows of [review]: who wrote it, when, their rating and how it starts. One that mentions spoilers says
 * so instead. The excerpt takes as much room whatever the review, so a row of cards lines up.
 */
@Composable
fun ReviewSummary(review: TitleReviewDTO, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium
    // A set height rather than minLines, which comes out a little taller for some texts than for others. A line
    // grows with its font, and Android enlarges large sizes less than small ones, so this scales the font alone.
    val lines = EXCERPT_LINES * (style.lineHeight.value / style.fontSize.value)
    val excerpt = Modifier.height(with(LocalDensity.current) { style.fontSize.toDp() } * lines)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ReviewByline(review)
        if (review.spoilers) {
            Row(excerpt, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.VisibilityOff, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                Text(quayString(Res.string.reviews_spoilers), style = style, color = colors.onSurfaceVariant)
            }
        } else {
            Text(
                remember(review) { review.text.take(EXCERPT_CHARS).replace(Whitespace, " ") },
                excerpt,
                style = style,
                color = colors.onSurface,
                maxLines = EXCERPT_LINES,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Who wrote [review], when, and the rating they gave, if any. */
@Composable
internal fun ReviewByline(review: TitleReviewDTO, modifier: Modifier = Modifier, large: Boolean = false) {
    val tag = LocalQuayLanguage.current.uiTag
    val date = remember(review, tag) {
        formatFullDate(review.createdAt.toLocalDateTime(TimeZone.currentSystemDefault()).date, tag)
    }
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                review.author,
                style = (if (large) type.titleLarge else type.titleSmall).copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurface,
                maxLines = if (large) 2 else 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(date, style = if (large) type.bodyMedium else type.bodySmall, color = colors.onSurfaceVariant)
        }
        review.rating?.let { ReviewRating(it) }
    }
}

@Composable
private fun ReviewRating(rating: Double) {
    val value = if (rating % 1.0 == 0.0) rating.toInt().toString() else rating.toString()
    val description = quayString(Res.string.reviews_rating, value)
    Row(
        Modifier.clearAndSetSemantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Star, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        Text(
            "$value/10",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
