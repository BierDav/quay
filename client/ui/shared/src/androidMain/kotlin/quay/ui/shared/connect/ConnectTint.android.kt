package quay.ui.shared.connect

import coil3.request.ImageRequest
import coil3.request.allowHardware

// A hardware bitmap lives on the GPU, where a software canvas cannot read it.
internal actual fun ImageRequest.Builder.readablePixels(): ImageRequest.Builder = allowHardware(false)
