package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asSkiaColorFilter
import androidx.compose.ui.graphics.skiaCanvas
import io.github.yukonga.kanvassvg.graphics.Canvas
import org.jetbrains.skia.Paint as SkPaint
import org.jetbrains.skia.Picture
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect as SkRect
import kotlin.math.ceil

internal actual class SvgDisplayList(
    private val picture: Picture,
    actual val width: Float,
    actual val height: Float,
) {
    actual fun isValid(): Boolean = !picture.isClosed

    actual fun replayInViewport(canvas: Canvas): Boolean {
        if (picture.isClosed) return false
        // drawPicture preserves the caller's matrix and clip.
        canvas.native.drawPicture(picture)
        return true
    }

    actual fun replay(composeCanvas: ComposeCanvas, targetWidth: Float, targetHeight: Float): Boolean {
        if (picture.isClosed) return false
        val target = composeCanvas.skiaCanvas
        val save = target.save()
        try {
            target.clipRect(0f, 0f, targetWidth, targetHeight, antiAlias = false)
            if (targetWidth != width || targetHeight != height) {
                target.scale(targetWidth / width, targetHeight / height)
            }
            target.drawPicture(picture)
        } finally {
            target.restoreToCount(save)
        }
        return true
    }

    actual fun dispose() {
        if (!picture.isClosed) picture.close()
    }
}

internal actual fun recordSvgDisplayList(
    composeCanvas: ComposeCanvas,
    recordWidth: Float,
    recordHeight: Float,
    draw: (Canvas) -> Unit,
): SvgDisplayList? {
    val intW = ceil(recordWidth).toInt().coerceAtLeast(1)
    val intH = ceil(recordHeight).toInt().coerceAtLeast(1)
    val recorder = PictureRecorder()
    var picture: Picture? = null
    return try {
        val skCanvas = recorder.beginRecording(SkRect.makeWH(recordWidth, recordHeight))
        val canvas = Canvas(skCanvas, intW, intH, Canvas.Target.Recording)
        draw(canvas)
        picture = recorder.finishRecordingAsPicture()
        SvgDisplayList(picture, recordWidth, recordHeight)
    } catch (error: Throwable) {
        picture?.close()
        throw error
    } finally {
        recorder.close()
    }
}

internal actual fun withSvgPainterLayer(
    composeCanvas: ComposeCanvas,
    width: Float,
    height: Float,
    alpha: Float,
    colorFilter: ColorFilter?,
    draw: () -> Unit,
) {
    val skCanvas = composeCanvas.skiaCanvas
    val paint = SkPaint().apply {
        this.alpha = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        this.colorFilter = colorFilter?.asSkiaColorFilter()
    }
    val save = skCanvas.saveLayer(SkRect.makeWH(width, height), paint)
    try {
        draw()
    } finally {
        skCanvas.restoreToCount(save)
        paint.close()
    }
}
