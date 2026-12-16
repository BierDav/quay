package quay.ui.shared.connect

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// A mouse wheel's notch, as Android's ViewConfiguration scales it; touchpads arrive as pans in pixels instead.
internal actual val wheelStep: Dp = 64.dp
