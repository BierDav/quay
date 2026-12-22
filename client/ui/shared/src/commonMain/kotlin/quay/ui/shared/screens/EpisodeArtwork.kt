package quay.ui.shared.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import quay.ui.shared.tv.LocalTvMode

/**
 * Keep the show artwork subdued where an episode has no frame of its own. Android before 12 ignores blur,
 * and the TV browser skips it to keep scrolling cheap. Both still draw the dark overlay.
 */
@Composable
internal fun Modifier.episodePlaceholder(placeholder: Boolean): Modifier {
    if (!placeholder) return this
    val image = if (LocalTvMode.current) this else blur(8.dp)
    return image.drawWithContent {
        drawContent()
        drawRect(Color.Black.copy(alpha = 0.32f))
    }
}
