package quay.ui.shared.connect

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Browsers report touchpad scrolls in CSS pixels, which Compose takes one to one.
internal actual val wheelStep: Dp = 1.dp
