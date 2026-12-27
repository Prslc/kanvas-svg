package io.github.yukonga.kanvassvg

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.DefaultAlpha
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A Compose [Painter] that draws a [ParsedSvgDocument] directly onto the active GPU/native canvas,
 * reusing the document's display-list cache across frames and applying group alpha and
 * [ColorFilter] tinting via a native saveLayer without invalidating cached display lists.
 */
@OptIn(ExperimentalAtomicApi::class)
public class SvgPainter(
    public val document: ParsedSvgDocument,
    public val options: SvgRenderOptions = SvgRenderOptions.Default,
) : Painter() {
    private val lastLinkRegions = AtomicReference<List<SvgLinkRegion>>(emptyList())
    private var currentAlpha: Float = DefaultAlpha
    private var currentColorFilter: ColorFilter? = null

    override val intrinsicSize: Size by lazy { computeSvgPainterIntrinsicSize(document, options) }

    /** Clickable `<a>` regions recorded during the most recent draw pass, in the painter's drawn coordinate space. */
    public val linkRegions: List<SvgLinkRegion>
        get() = lastLinkRegions.load()

    /** Returns the topmost clickable `<a>` region from the most recent draw pass containing `(x, y)`, or null. */
    public fun hitTest(x: Float, y: Float): SvgLinkRegion? =
        SvgLinkRegion.hitTest(lastLinkRegions.load(), x, y)

    override fun applyAlpha(alpha: Float): Boolean {
        currentAlpha = alpha
        return true
    }

    override fun applyColorFilter(colorFilter: ColorFilter?): Boolean {
        currentColorFilter = colorFilter
        return true
    }

    override fun DrawScope.onDraw() {
        if (!size.width.isFinite() || !size.height.isFinite() || size.width <= 0f || size.height <= 0f) {
            lastLinkRegions.store(emptyList())
            return
        }
        if (!currentAlpha.isFinite() || currentAlpha <= 0f) {
            lastLinkRegions.store(emptyList())
            return
        }
        val alpha = currentAlpha.coerceIn(0f, 1f)
        val filter = currentColorFilter
        val execute = {
            when (val result = drawSvg(document, options)) {
                is SvgResult.Success -> lastLinkRegions.store(result.value)
                is SvgResult.Failure -> lastLinkRegions.store(emptyList())
            }
        }
        if (alpha < 1f || filter != null) {
            withSvgPainterLayer(drawContext.canvas, size.width, size.height, alpha, filter, execute)
        } else {
            execute()
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is SvgPainter && document === other.document && options == other.options

    override fun hashCode(): Int = 31 * document.hashCode() + options.hashCode()

    override fun toString(): String = "SvgPainter(document=$document, options=$options)"
}

internal fun computeSvgPainterIntrinsicSize(document: ParsedSvgDocument, options: SvgRenderOptions): Size {
    val needsFullMeasure = options.viewport != null ||
        options.darkMode ||
        options.fragment != null ||
        options.viewBox != null ||
        options.renderDpi != SvgRenderOptions.DEFAULT_RENDER_DPI ||
        options.additionalCss != null ||
        options.styleSheetLoader != null ||
        options.targetId != null ||
        options.cssVariables.isNotEmpty()
    val measured = if (needsFullMeasure) {
        document.measureLayoutSize(options)?.let { Size(it.width.toFloat(), it.height.toFloat()) }
    } else {
        val w = document.intrinsicWidth
        val h = document.intrinsicHeight
        val limit = options.maxLayoutSide.toFloat()
        if (w.isFinite() && h.isFinite() && w > 0f && h > 0f && w <= limit && h <= limit) Size(w, h) else null
    }
    return measured ?: Size.Unspecified
}

/**
 * Remembers an [SvgPainter] for an already-parsed [document] and [options].
 * Prefer parsing large SVGs off the UI thread and passing the resulting [ParsedSvgDocument] here.
 */
@Composable
public fun rememberSvgPainter(
    document: ParsedSvgDocument,
    options: SvgRenderOptions = SvgRenderOptions.Default,
): SvgPainter = remember(document, options) { SvgPainter(document, options) }

/**
 * Parses an inline SVG XML string and remembers an [SvgPainter], or returns `null` when parsing fails.
 * Changing [renderOptions] reuses the parsed document without reparsing XML.
 */
@Composable
public fun rememberSvgPainter(
    svg: String,
    parseOptions: SvgParseOptions = SvgParseOptions.Default,
    renderOptions: SvgRenderOptions = SvgRenderOptions.Default,
): SvgPainter? {
    val document = remember(svg, parseOptions) { parseSvgDocument(svg, parseOptions) } ?: return null
    return remember(document, renderOptions) { SvgPainter(document, renderOptions) }
}
