package quay.ui.shared.screens

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.launch
import quay.api.generated.models.TitleReviewDTO
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.reviews_close
import quay.ui.resources.reviews_open
import quay.ui.resources.reviews_scan
import quay.ui.shared.pairing.QrCodeImage
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.tvShowsOwnFocus

internal const val REVIEW_TEXT_TAG = "review-text"

/** Windows at least this wide show a review in a dialog; narrower ones in a bottom sheet. */
private val DialogMinWindowWidth = 600.dp

/** How much of the text in view Up and Down move it by. */
private const val KEY_SCROLL_SHARE = 0.5f

/**
 * Shows the one of [reviews] that was opened, if any, in full. Goes beside the page's list, not in it: a list drops the
 * items that leave the screen, as the reviews can when a phone is turned, and the open review with them.
 */
@Composable
fun OpenReview(reviews: TitleReviews, onOpenOriginal: (String) -> Unit, tv: Boolean = LocalTvMode.current) {
    val loaded = (reviews.state as? ReviewsState.Loaded)?.reviews ?: return
    val open = loaded.firstOrNull { it.id == reviews.openId } ?: return
    ReviewReader(open, onOpenOriginal, onClose = { reviews.openId = null }, tv)
}

/**
 * One review in full: a sheet in a narrow window, a dialog in a wide one. A stranger wrote it, so its text is drawn as
 * plain text: Markdown and HTML show as they were written, and nothing in it can be opened. The review on TMDB opens
 * with [onOpenOriginal]. On a [tv] the remote's Up and Down scroll the text and Back closes it, and as a TV has no
 * browser to read it in, a QR code takes the original to a phone.
 */
@Composable
private fun ReviewReader(review: TitleReviewDTO, onOpenOriginal: (String) -> Unit, onClose: () -> Unit, tv: Boolean) {
    // A TV remote's Back can arrive as a back event that only the page under the dialog hears.
    val back = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(back, isBackEnabled = true, onBackCompleted = onClose)
    val window = LocalWindowInfo.current.containerSize
    val (width, height) = with(LocalDensity.current) { window.width.toDp() to window.height.toDp() }
    if (!tv && width < DialogMinWindowWidth) {
        ReviewSheet(review, onOpenOriginal, onClose)
        return
    }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .widthIn(max = minOf(if (tv) 780.dp else 640.dp, width - 48.dp))
                .heightIn(max = height - if (tv) 54.dp else 64.dp),
        ) {
            if (tv) TvReview(review) else DialogReview(review, onOpenOriginal, onClose)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReviewSheet(review: TitleReviewDTO, onOpenOriginal: (String) -> Unit, onClose: () -> Unit) {
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.navigationBarsPadding().padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ReviewByline(review, large = true)
            ReviewText(review, MaterialTheme.colorScheme.surfaceContainerLow, Modifier.weight(1f, fill = false))
            OpenOriginalButton(review, onOpenOriginal, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun DialogReview(review: TitleReviewDTO, onOpenOriginal: (String) -> Unit, onClose: () -> Unit) {
    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            ReviewByline(review, Modifier.weight(1f), large = true)
            IconButton(onClose) { Icon(Icons.Rounded.Close, quayString(Res.string.reviews_close)) }
        }
        KeyScrolledReviewText(review, Modifier.weight(1f, fill = false))
        OpenOriginalButton(review, onOpenOriginal, Modifier.align(Alignment.End))
    }
}

@Composable
private fun TvReview(review: TitleReviewDTO) {
    Row(Modifier.padding(28.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ReviewByline(review, large = true)
            KeyScrolledReviewText(review, Modifier.weight(1f, fill = false))
        }
        Column(Modifier.width(132.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            QrCodeImage(review.url, review.url, Modifier.size(132.dp))
            Text(
                quayString(Res.string.reviews_scan),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun OpenOriginalButton(review: TitleReviewDTO, onOpen: (String) -> Unit, modifier: Modifier = Modifier) {
    FilledTonalButton(onClick = { onOpen(review.url) }, modifier = modifier) {
        Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.padding(end = 8.dp).size(18.dp))
        Text(quayString(Res.string.reviews_open))
    }
}

/**
 * The text with focus from the start, so a keyboard's or a remote's Up and Down scroll it. Nothing else has focus here,
 * so it needs no ring, and the one on the page behind goes ([tvShowsOwnFocus]).
 */
@Composable
private fun KeyScrolledReviewText(review: TitleReviewDTO, modifier: Modifier = Modifier) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    ReviewText(
        review,
        MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier
            .onKeyEvent { event ->
                val direction = when (event.key) {
                    Key.DirectionDown -> 1
                    Key.DirectionUp -> -1
                    else -> return@onKeyEvent false
                }
                if (event.type == KeyEventType.KeyDown) {
                    scope.launch { scroll.animateScrollBy(direction * scroll.viewportSize * KEY_SCROLL_SHARE) }
                }
                true
            }
            .focusRequester(focus)
            .tvShowsOwnFocus()
            .focusable(),
        scroll,
    )
}

/** The whole review, scrolling, and fading into [background] at the bottom while more of it follows. */
@Composable
private fun ReviewText(
    review: TitleReviewDTO,
    background: Color,
    modifier: Modifier = Modifier,
    scroll: ScrollState = rememberScrollState(),
) {
    Box(modifier) {
        Text(
            review.text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth().verticalScroll(scroll).testTag(REVIEW_TEXT_TAG),
        )
        if (scroll.canScrollForward) {
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(40.dp)
                    .background(Brush.verticalGradient(listOf(background.copy(alpha = 0f), background))),
            )
        }
    }
}
