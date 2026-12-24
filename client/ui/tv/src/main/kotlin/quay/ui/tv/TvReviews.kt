package quay.ui.tv

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import quay.api.generated.models.TitleReviewDTO
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.action_retry
import quay.ui.resources.reviews_failed
import quay.ui.resources.reviews_none
import quay.ui.resources.reviews_source
import quay.ui.resources.reviews_title
import quay.ui.shared.screens.OpenReview
import quay.ui.shared.screens.ReviewSummary
import quay.ui.shared.screens.ReviewsState
import quay.ui.shared.screens.TitleReviews
import quay.ui.shared.tv.tvShowWhole
import quay.ui.theme.QuayTheme

private const val RETRY_FOCUS = "reviews-retry"

/** Focus key of the first review, which takes focus from the Retry button that brought the reviews. */
private const val FIRST_REVIEW_FOCUS = "review:first"

/**
 * A title page's reviews on the TV: a row of cards that OK opens in full ([OpenReview]), or one line when there are
 * none or they didn't load. Nothing shows while they load, as for the page's other rows.
 */
@Composable
internal fun TvReviews(reviews: TitleReviews, focus: TvFocusMemory, modifier: Modifier = Modifier) {
    val state = reviews.state
    if (state is ReviewsState.Loading) return
    val loaded = (state as? ReviewsState.Loaded)?.reviews.orEmpty()
    // Retry goes once it was answered. If it still had focus, that has to go somewhere.
    val retryHadFocus = remember(state) { state is ReviewsState.Loaded && focus.focusedKey == RETRY_FOCUS }
    LaunchedEffect(retryHadFocus) {
        if (retryHadFocus) focus.restoreKey = if (loaded.isEmpty()) TITLE_INITIAL_FOCUS else FIRST_REVIEW_FOCUS
    }
    Column(modifier.fillMaxWidth().tvShowWhole(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val inset = Modifier.padding(horizontal = TvSafeHorizontal)
        Text(quayString(Res.string.reviews_title), inset, style = MaterialTheme.typography.titleMedium)
        Text(
            quayString(
                when {
                    loaded.isNotEmpty() -> Res.string.reviews_source
                    state is ReviewsState.Loaded -> Res.string.reviews_none
                    else -> Res.string.reviews_failed
                },
            ),
            inset,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (loaded.isNotEmpty()) {
            TvReviewShelf(loaded, focus, onOpen = { reviews.openId = it })
        } else if (state is ReviewsState.Failed) {
            TvButton(
                onClick = reviews::retry,
                modifier = inset.padding(vertical = 8.dp).restorableFocus(focus, RETRY_FOCUS),
                outlined = true,
            ) { Text(quayString(Res.string.action_retry)) }
        }
    }
    QuayTheme { OpenReview(reviews, onOpenOriginal = {}, tv = true) }
}

@Composable
private fun TvReviewShelf(reviews: List<TitleReviewDTO>, focus: TvFocusMemory, onOpen: (String) -> Unit) {
    TvShelf(title = null, focus = focus, focusKeys = reviews.map { "review:${it.id}" }) {
        itemsIndexed(reviews, key = { _, review -> review.id }) { index, review ->
            val interaction = remember { MutableInteractionSource() }
            val focused by interaction.collectIsFocusedAsState()
            val first = if (index == 0) {
                Modifier.restorableFocus(focus, FIRST_REVIEW_FOCUS, track = false)
            } else {
                Modifier
            }
            TvCardFrame(
                onClick = { onOpen(review.id) },
                interaction = interaction,
                focused = focused,
                modifier = Modifier.width(300.dp).then(first).restorableFocus(focus, "review:${review.id}"),
            ) {
                QuayTheme { ReviewSummary(review, Modifier.padding(16.dp)) }
            }
        }
    }
}
