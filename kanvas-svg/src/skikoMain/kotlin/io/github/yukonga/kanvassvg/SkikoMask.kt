package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Bitmap
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.ColorFilter
import org.jetbrains.skia.ColorMatrix
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Shader
import org.jetbrains.skia.impl.use

internal actual fun compositeMasks(target: Bitmap, layers: List<SvgMaskRaster>) {
    if (layers.any { it.linear }) {
        SvgMaskPixels(target.width, target.height, streaming = false).composite(target, layers)
        return
    }
    // Materialize no intermediate alpha bitmap: Skia evaluates the whole tree in the
    // same raster pipeline as DST_IN, including fractional luminance and opacity.
    var coverage = layers.first().coverageShader()
    try {
        for (i in 1 until layers.size) {
            val layer = layers[i]
            val mode = when (layer.operation) {
                MaskOperation.Add -> BlendMode.SRC_OVER
                MaskOperation.Subtract -> BlendMode.SRC_OUT
                MaskOperation.Intersect -> BlendMode.SRC_IN
                MaskOperation.Exclude -> BlendMode.XOR
            }
            val next = layer.coverageShader().use { Shader.makeBlend(mode, coverage, it) }
            coverage.close()
            coverage = next
        }
        Paint().use { paint ->
            paint.shader = coverage
            paint.blendMode = BlendMode.DST_IN
            target.newCanvas().drawPaint(paint)
        }
    } finally {
        coverage.close()
    }
}

private fun SvgMaskRaster.coverageShader(): Shader {
    val input = bitmap.freeze().makeShader()
    // Use just alpha for an alpha mask, keeping fractional blends in the same
    // floating-point pipeline as luminance masks until the destination write.
    return input.use { shader ->
        if (luminance) return@use shader.makeWithColorFilter(ColorFilter.luma)
        val alpha = ColorMatrix(
            0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )
        ColorFilter.makeMatrix(alpha).use { shader.makeWithColorFilter(it) }
    }
}
