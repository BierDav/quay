package quay.ui.player

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import quay.api.connect.ConnectVideoProcessing
import quay.data.model.VideoState
import quay.data.model.toVideoProcessing
import quay.ui.shared.screens.processingText

/** A replacement may be processing for the same episode while the original is playing. */
@Composable
fun PlayerProcessingStatus(
    videoId: String,
    processing: StateFlow<List<ConnectVideoProcessing>>?,
    modifier: Modifier = Modifier,
) {
    val rows = processing?.collectAsStateWithLifecycle()?.value ?: return
    val current = rows.firstOrNull { it.id == videoId }?.toVideoProcessing() ?: return
    if (current.state == VideoState.READY || current.state == VideoState.UNKNOWN) return
    Text(
        text = processingText(current).line,
        color = playerInk,
        style = MaterialTheme.typography.labelLarge,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.playerBackdrop(RoundedCornerShape(16.dp), playerShade)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}
