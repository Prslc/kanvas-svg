package io.github.yukonga.kanvassvg

import android.graphics.Paint as AndroidPaint
import android.graphics.RenderNode
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asAndroidColorFilter
import androidx.compose.ui.graphics.nativeCanvas
import io.github.yukonga.kanvassvg.graphics.Canvas
import kotlin.math.ceil

internal actual class SvgDisplayList(
    node: RenderNode,
    actual val width: Float,
    actual val height: Float,
) {
    private var node: RenderNode? = node

    actual fun isValid(): Boolean = node?.hasDisplayList() == true

    actual fun replay(composeCanvas: ComposeCanvas, targetWidth: Float, targetHeight: Float): Boolean {
        val target = composeCanvas.nativeCanvas
        val node = node ?: return false
        if (!target.isHardwareAccelerated || !node.hasDisplayList()) return false
        val save = target.save()
        try {
            target.clipRect(0f, 0f, targetWidth, targetHeight)
            if (targetWidth != width || targetHeight != height) {
                target.scale(targetWidth / width, targetHeight / height)
            }
            target.drawRenderNode(node)
        } finally {
            target.restoreToCount(save)
        }
        return true
    }

    actual fun dispose() {
        // drawRenderNode records a reference. The parent can still be waiting for its first frame.
        node = null
    }
}

internal actual fun recordSvgDisplayList(
    composeCanvas: ComposeCanvas,
    recordWidth: Float,
    recordHeight: Float,
    draw: (Canvas) -> Unit,
): SvgDisplayList? {
    if (!composeCanvas.nativeCanvas.isHardwareAccelerated) return null
    val intW = ceil(recordWidth).toInt().coerceAtLeast(1)
    val intH = ceil(recordHeight).toInt().coerceAtLeast(1)
    val node = RenderNode("KanvasSvgDisplayList").apply {
        setPosition(0, 0, intW, intH)
        setClipToBounds(true)
    }
    var complete = false
    val recording = node.beginRecording(intW, intH)
    try {
        val canvas = Canvas(recording, intW, intH, ownsCanvas = true)
        draw(canvas)
        complete = true
    } finally {
        node.endRecording()
        if (!complete) node.discardDisplayList()
    }
    return SvgDisplayList(node, recordWidth, recordHeight)
}

internal actual fun withSvgPainterLayer(
    composeCanvas: ComposeCanvas,
    width: Float,
    height: Float,
    alpha: Float,
    colorFilter: ColorFilter?,
    draw: () -> Unit,
) {
    val native = composeCanvas.nativeCanvas
    val paint = AndroidPaint().apply {
        this.alpha = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        this.colorFilter = colorFilter?.asAndroidColorFilter()
    }
    val save = native.saveLayer(0f, 0f, width, height, paint)
    try {
        draw()
    } finally {
        native.restoreToCount(save)
    }
}
