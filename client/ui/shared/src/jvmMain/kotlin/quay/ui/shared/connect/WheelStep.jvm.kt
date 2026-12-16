package quay.ui.shared.connect

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// macOS sends touchpad scrolls in fine units that Compose scales by 10 dp; other desktops' wheel lines by 32 dp.
internal actual val wheelStep: Dp =
    if (System.getProperty("os.name").orEmpty().startsWith("Mac")) 10.dp else 32.dp
