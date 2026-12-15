package quay.ui.shared.connect

import coil3.request.ImageRequest

// Skia's bitmaps are readable as they are.
internal actual fun ImageRequest.Builder.readablePixels(): ImageRequest.Builder = this
