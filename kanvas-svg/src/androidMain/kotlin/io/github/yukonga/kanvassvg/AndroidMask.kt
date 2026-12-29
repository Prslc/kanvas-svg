package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Bitmap

// The offscreen target is a software bitmap. Android's Canvas cannot use RuntimeShader
// here, and combining DST_IN draws per layer would quantize intermediate coverage.
internal actual fun compositeMasks(target: Bitmap, layers: List<SvgMaskRaster>) {
    SvgMaskPixels(target.width, target.height, streaming = false).composite(target, layers)
}
