package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Bitmap
import io.github.yukonga.kanvassvg.graphics.BlendMode
import io.github.yukonga.kanvassvg.graphics.Canvas
import io.github.yukonga.kanvassvg.graphics.Color
import io.github.yukonga.kanvassvg.graphics.Matrix
import io.github.yukonga.kanvassvg.graphics.Rect
import io.github.yukonga.kanvassvg.graphics.RectF
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal const val PLATFORM_FILTER_SOURCE_GRAPHIC = -1
internal const val PLATFORM_FILTER_SOURCE_ALPHA = -2

internal const val PLATFORM_LIGHT_DISTANT = 0
internal const val PLATFORM_LIGHT_POINT = 1
internal const val PLATFORM_LIGHT_SPOT = 2

internal const val PLATFORM_CONVOLVE_MAX_ORDER = 5
internal const val PLATFORM_TRANSFER_LUT_SIZE = 256

internal enum class PlatformFilterEdgeMode { NONE, DUPLICATE, WRAP }

internal fun isAxisAlignedPositiveScale(matrix: Matrix, values: FloatArray = FloatArray(9)): Boolean {
    matrix.getValues(values)
    return values[0] > 0f && values[4] > 0f && values[1] == 0f && values[3] == 0f &&
        values[6] == 0f && values[7] == 0f && values[8] == 1f
}

internal sealed interface PlatformFilterOp {
    val region: Rect

    class Flood(
        override val region: Rect,
        val color: SvgFlood,
    ) : PlatformFilterOp {
        val colorArgb: Int get() = color.argb
    }

    class Offset(
        val input: Int,
        override val region: Rect,
        val dx: Float,
        val dy: Float,
    ) : PlatformFilterOp

    class GaussianBlur(
        val input: Int,
        override val region: Rect,
        val sigmaX: Float,
        val sigmaY: Float,
        val edgeMode: PlatformFilterEdgeMode,
        val srgb: Boolean,
    ) : PlatformFilterOp

    class DropShadow(
        val input: Int,
        override val region: Rect,
        val dx: Float,
        val dy: Float,
        val sigmaX: Float,
        val sigmaY: Float,
        val colorArgb: Int,
        val srgb: Boolean,
    ) : PlatformFilterOp

    class ColorMatrix(
        val input: Int,
        override val region: Rect,
        val matrix: FloatArray,
        val srgb: Boolean,
    ) : PlatformFilterOp

    class ComponentTransfer(
        val input: Int,
        override val region: Rect,
        val redFunc: SvgTransferFunc?,
        val greenFunc: SvgTransferFunc?,
        val blueFunc: SvgTransferFunc?,
        val alphaFunc: SvgTransferFunc?,
        val srgb: Boolean,
    ) : PlatformFilterOp {
        val isIdentity: Boolean get() = redFunc == null && greenFunc == null && blueFunc == null && alphaFunc == null
        val hasDiscrete: Boolean get() = redFunc is DiscreteTransfer || greenFunc is DiscreteTransfer ||
            blueFunc is DiscreteTransfer || alphaFunc is DiscreteTransfer
    }

    class Blend(
        val first: Int,
        val second: Int,
        override val region: Rect,
        val mode: BlendMode,
        val srgb: Boolean,
    ) : PlatformFilterOp

    class Composite(
        val first: Int,
        val second: Int,
        override val region: Rect,
        val operator: String,
        val k1: Float,
        val k2: Float,
        val k3: Float,
        val k4: Float,
        val srgb: Boolean,
    ) : PlatformFilterOp

    class Merge(
        val inputs: IntArray,
        override val region: Rect,
        val srgb: Boolean,
    ) : PlatformFilterOp

    class Morphology(
        val input: Int,
        override val region: Rect,
        val radiusX: Int,
        val radiusY: Int,
        val dilate: Boolean,
        val srgb: Boolean,
    ) : PlatformFilterOp

    class Turbulence(
        override val region: Rect,
        val scaleX: Float,
        val scaleY: Float,
        val originX: Float,
        val originY: Float,
        val periodX: Int,
        val periodY: Int,
        val wrapX: Int,
        val wrapY: Int,
        val octaves: Int,
        val fractal: Boolean,
        val seed: Long,
        val srgb: Boolean,
    ) : PlatformFilterOp

    class DisplacementMap(
        val input: Int,
        val map: Int,
        override val region: Rect,
        val scaleX: Float,
        val scaleY: Float,
        val xChannel: Int,
        val yChannel: Int,
        val srgb: Boolean,
        val flood: Flood?,
    ) : PlatformFilterOp

    class ConvolveMatrix(
        val input: Int,
        override val region: Rect,
        val inputBounds: Rect,
        val orderX: Int,
        val orderY: Int,
        val weights: FloatArray,
        val targetX: Int,
        val targetY: Int,
        val bias: Float,
        val dx: Float,
        val dy: Float,
        val edgeMode: PlatformFilterEdgeMode,
        val preserveAlpha: Boolean,
        val srgb: Boolean,
    ) : PlatformFilterOp

    class Lighting(
        val input: Int,
        override val region: Rect,
        val inputBounds: Rect,
        val specular: Boolean,
        val lightType: Int,
        val intensity: Float,
        val exponent: Float,
        val surfaceScale: Float,
        val lightColorR: Float,
        val lightColorG: Float,
        val lightColorB: Float,
        val dx: Float,
        val dy: Float,
        val surfaceScaleX: Float,
        val surfaceScaleY: Float,
        val originX: Float,
        val originY: Float,
        val lightX: Float,
        val lightY: Float,
        val lightZ: Float,
        val axisX: Float,
        val axisY: Float,
        val axisZ: Float,
        val spotCutoff: Float,
        val spotExponent: Float,
        val srgb: Boolean,
    ) : PlatformFilterOp

    class Tile(
        val input: Int,
        val tileRect: Rect,
        override val region: Rect,
    ) : PlatformFilterOp
}

internal class PlatformSvgFilterGraph(
    val width: Int,
    val height: Int,
    val sourceRegion: Rect,
    val ops: List<PlatformFilterOp>,
    val outputIndex: Int,
    val estimatedWork: Long,
) {
    // Filter Effects 1 §9.4: a spatial operation can read beyond the hard clip.
    // Mark its actual input, not every result in the graph. Point operations only
    // read the output pixel and cannot bring an out-of-bounds sample back inside.
    private var crops: BooleanArray? = null
    val needsIntermediateCrop: Boolean get() = crops != null
    fun needsCrop(index: Int): Boolean = crops?.get(index) == true

    // SourceAlpha is premultiplied black. These operations cannot introduce RGB,
    // so neither transfer curve changes any channel. Never infer this from pixels.
    private var alphaOnly: BooleanArray? = null
    fun isAlphaOnly(ref: Int): Boolean = ref == PLATFORM_FILTER_SOURCE_ALPHA || ref >= 0 && alphaOnly?.get(ref) == true

    init {
        for ((index, op) in ops.withIndex()) {
            val spatialInput = when (op) {
                is PlatformFilterOp.Offset -> op.input.takeIf { op.dx != 0f || op.dy != 0f }
                is PlatformFilterOp.GaussianBlur -> op.input.takeIf { op.sigmaX > 0f || op.sigmaY > 0f }
                is PlatformFilterOp.DropShadow -> op.input.takeIf { op.dx != 0f || op.dy != 0f || op.sigmaX > 0f || op.sigmaY > 0f }
                is PlatformFilterOp.Morphology -> op.input.takeIf { op.radiusX > 0 || op.radiusY > 0 }
                is PlatformFilterOp.DisplacementMap -> op.input.takeIf { op.scaleX != 0f || op.scaleY != 0f }
                is PlatformFilterOp.ConvolveMatrix -> op.input
                is PlatformFilterOp.Lighting -> op.input
                is PlatformFilterOp.Tile -> op.input
                is PlatformFilterOp.Flood, is PlatformFilterOp.Turbulence, is PlatformFilterOp.ColorMatrix,
                is PlatformFilterOp.ComponentTransfer, is PlatformFilterOp.Blend, is PlatformFilterOp.Composite,
                is PlatformFilterOp.Merge -> null
            }
            if (spatialInput != null && spatialInput >= 0) {
                val flags = crops ?: BooleanArray(ops.size).also { crops = it }
                flags[spatialInput] = true
            }
            val preservesAlphaOnly = when (op) {
                is PlatformFilterOp.Offset -> isAlphaOnly(op.input)
                is PlatformFilterOp.GaussianBlur -> isAlphaOnly(op.input)
                is PlatformFilterOp.Morphology -> isAlphaOnly(op.input)
                is PlatformFilterOp.Tile -> isAlphaOnly(op.input)
                is PlatformFilterOp.Merge -> op.inputs.all { isAlphaOnly(it) }
                is PlatformFilterOp.Flood, is PlatformFilterOp.Turbulence, is PlatformFilterOp.ColorMatrix,
                is PlatformFilterOp.ComponentTransfer, is PlatformFilterOp.Blend, is PlatformFilterOp.Composite,
                is PlatformFilterOp.DisplacementMap, is PlatformFilterOp.ConvolveMatrix, is PlatformFilterOp.Lighting,
                is PlatformFilterOp.DropShadow -> false
            }
            if (preservesAlphaOnly) {
                val flags = alphaOnly ?: BooleanArray(ops.size).also { alphaOnly = it }
                flags[index] = true
            }
        }
    }
}

internal fun cssFilterMatrix20(function: CssFilter.Adjustment): FloatArray {
    val d = cssAdjustmentMatrixDouble(function)
    return FloatArray(20) { d[it].toFloat() }
}

/**
 * Evaluate §9.7 at each straight 8-bit source code, not between pre-clamped samples.
 * Each row stores 16-bit output (R=hi, G=lo). Alpha never goes through the color transfer curve.
 */
internal fun buildComponentTransferLutPixels(op: PlatformFilterOp.ComponentTransfer): IntArray {
    val size = PLATFORM_TRANSFER_LUT_SIZE
    val pixels = IntArray(size * 4)
    fun row(channel: Int, fn: SvgTransferFunc?) {
        val linear = !op.srgb && channel != 3 && fn != null
        for (i in 0 until size) {
            val code = i.toDouble() / (size - 1)
            val input = if (linear) svgSrgbToLinearChannel(code) else code
            val output = (fn?.invoke(input) ?: input).coerceIn(0.0, 1.0)
            val encoded = if (linear) svgLinearToSrgbChannel(output) else output
            val q = (encoded * 65535.0).roundToInt()
            pixels[channel * size + i] = 0xff000000.toInt() or ((q ushr 8) shl 16) or ((q and 0xff) shl 8)
        }
    }
    row(0, op.redFunc)
    row(1, op.greenFunc)
    row(2, op.blueFunc)
    row(3, op.alphaFunc)
    return pixels
}

internal fun compilePlatformSvgFilter(
    filter: SvgNode,
    surfaceWidth: Int,
    surfaceHeight: Int,
    unitX: Double,
    unitY: Double,
    originX: Double,
    originY: Double,
    relativeWidth: Float,
    relativeHeight: Float,
    surfaceScaleX: Double = unitX,
    surfaceScaleY: Double = unitY,
    zScale: Double = 1.0,
    viewport: SvgViewport? = null,
    sampleClip: Rect? = null,
    filterBounds: RectF? = null,
    styleOf: (SvgNode) -> SvgStyle,
    colorFor: (SvgStyle, String) -> Int?,
): PlatformSvgFilterGraph? {
    if (surfaceWidth <= 0 || surfaceHeight <= 0) return null
    val surfaceArea = surfaceWidth.toLong() * surfaceHeight
    if (surfaceArea > MAX_FILTER_PIXELS) return null
    if (!unitX.isFinite() || !unitY.isFinite() || unitX < 0.0 || unitY < 0.0 || !originX.isFinite() || !originY.isFinite()) {
        return null
    }

    val surface = FilterRect(0, 0, surfaceWidth, surfaceHeight).clippedSurface(sampleClip, filterBounds)
    if (surface.isEmpty) return null
    val surfaceRect = sampleClip ?: surface.samples()
    val ops = ArrayList<PlatformFilterOp>()
    val names = HashMap<String, Int>()
    val opRegions = ArrayList<FilterRect>()
    var estimatedWork = surfaceArea

    fun resolveInput(raw: String?, implicit: Int): Int? = when (val name = raw?.trim()) {
        null, "" -> implicit
        "SourceGraphic" -> PLATFORM_FILTER_SOURCE_GRAPHIC
        "SourceAlpha" -> PLATFORM_FILTER_SOURCE_ALPHA
        "BackgroundImage", "BackgroundAlpha", "FillPaint", "StrokePaint" -> null
        else -> names[name] ?: implicit
    }

    fun inputRegion(ref: Int): FilterRect = if (ref < 0) surface else opRegions[ref]
    fun inputSamples(ref: Int): Rect = if (ref < 0) surfaceRect else ops[ref].region

    fun inputUnion(first: Int, second: Int): FilterRect =
        if (first < 0 || second < 0) surface else opRegions[first].union(opRegions[second])

    fun primitiveRegion(node: SvgNode, base: FilterRect, style: SvgStyle): Rect {
        val region = surface.primitiveRegion(node, base, style, originX, originY, unitX, unitY, relativeWidth, relativeHeight, viewport)
        opRegions.add(region)
        return if (region === surface) surfaceRect else region.samples()
    }

    var implicitInput = PLATFORM_FILTER_SOURCE_GRAPHIC
    for (node in filter.children) {
        if (!isFilterPrimitiveName(node.name)) continue
        if (ops.size >= MAX_FILTER_STEPS) return null
        val style = styleOf(node)
        val srgb = style["color-interpolation-filters"].equals("sRGB", ignoreCase = true)

        val op: PlatformFilterOp = when (node.name) {
            "feFlood" -> {
                val region = primitiveRegion(node, surface, style)
                PlatformFilterOp.Flood(region, svgFlood(style, colorFor))
            }
            "feOffset" -> {
                val input = resolveInput(node["in"], implicitInput) ?: return null
                val region = primitiveRegion(node, inputRegion(input), style)
                val dx = (svgFilterNumber(node, "dx") * unitX).toFloat()
                val dy = (svgFilterNumber(node, "dy") * unitY).toFloat()
                if (!dx.isFinite() || !dy.isFinite()) return null
                PlatformFilterOp.Offset(input, region, dx, dy)
            }
            "feGaussianBlur" -> {
                val input = resolveInput(node["in"], implicitInput) ?: return null
                val inRegion = inputRegion(input)
                val region = primitiveRegion(node, inRegion, style)
                val (rawX, rawY) = try { svgFilterPair(node, "stdDeviation", 0.0) } catch (_: IllegalArgumentException) { return null }
                if (rawX < 0.0 || rawY < 0.0) return null
                val sx = (rawX * unitX).toFloat()
                val sy = (rawY * unitY).toFloat()
                if (!sx.isFinite() || !sy.isFinite() || sx > MAX_PLATFORM_BLUR_SIGMA || sy > MAX_PLATFORM_BLUR_SIGMA) return null
                val edge = when (node["edgeMode"]) {
                    null, "none" -> PlatformFilterEdgeMode.NONE
                    "duplicate" -> PlatformFilterEdgeMode.DUPLICATE
                    "wrap" -> PlatformFilterEdgeMode.WRAP
                    else -> return null
                }
                // Filter Effects 1 extends edgeMode="duplicate" from the input subregion, whereas
                // Skia/Android CLAMP tile modes clamp to the output crop rect.
                if (edge == PlatformFilterEdgeMode.DUPLICATE && inputSamples(input) != region) return null
                estimatedWork += surfaceArea * 4L
                PlatformFilterOp.GaussianBlur(input, region, sx, sy, edge, srgb)
            }
            "feDropShadow" -> {
                val input = resolveInput(node["in"], implicitInput) ?: return null
                val region = primitiveRegion(node, inputRegion(input), style)
                val dx = (try { svgFilterNumber(node, "dx", 2.0) } catch (_: IllegalArgumentException) { return null } * unitX).toFloat()
                val dy = (try { svgFilterNumber(node, "dy", 2.0) } catch (_: IllegalArgumentException) { return null } * unitY).toFloat()
                val (rawX, rawY) = try { svgFilterPair(node, "stdDeviation", 2.0) } catch (_: IllegalArgumentException) { return null }
                if (rawX < 0.0 || rawY < 0.0) return null
                val sx = (rawX * unitX).toFloat()
                val sy = (rawY * unitY).toFloat()
                if (!dx.isFinite() || !dy.isFinite() || !sx.isFinite() || !sy.isFinite() ||
                    sx > MAX_PLATFORM_BLUR_SIGMA || sy > MAX_PLATFORM_BLUR_SIGMA
                ) return null
                val argb = svgFlood(style, colorFor).argb
                estimatedWork += surfaceArea * 5L
                PlatformFilterOp.DropShadow(input, region, dx, dy, sx, sy, argb, srgb)
            }
            "feColorMatrix" -> {
                val input = resolveInput(node["in"], implicitInput) ?: return null
                val region = primitiveRegion(node, inputRegion(input), style)
                val values = try {
                    svgColorMatrixValues(node)
                } catch (_: IllegalArgumentException) {
                    return null
                }
                val floats = if (values == null) {
                    floatArrayOf(
                        1f, 0f, 0f, 0f, 0f,
                        0f, 1f, 0f, 0f, 0f,
                        0f, 0f, 1f, 0f, 0f,
                        0f, 0f, 0f, 1f, 0f,
                    )
                } else {
                    FloatArray(20) { values[it].toFloat() }
                }
                PlatformFilterOp.ColorMatrix(input, region, floats, srgb)
            }
            "feComponentTransfer" -> {
                val input = resolveInput(node["in"], implicitInput) ?: return null
                val region = primitiveRegion(node, inputRegion(input), style)
                val transfer = try {
                    PlatformFilterOp.ComponentTransfer(
                        input, region,
                        svgTransferFunction(node, "feFuncR"), svgTransferFunction(node, "feFuncG"),
                        svgTransferFunction(node, "feFuncB"), svgTransferFunction(node, "feFuncA"), srgb,
                    )
                } catch (_: IllegalArgumentException) {
                    return null
                }
                // A previous primitive can produce any fractional value. Rounding it to a source
                // code can cross a discrete step or a steep continuous segment.
                if (input >= 0 && !transfer.isIdentity) return null
                transfer
            }
            "feBlend" -> {
                val first = resolveInput(node["in"], implicitInput) ?: return null
                val second = resolveInput(node["in2"], implicitInput) ?: return null
                val region = primitiveRegion(node, inputUnion(first, second), style)
                val mode = svgFilterBlendMode(node["mode"] ?: "normal") ?: return null
                PlatformFilterOp.Blend(first, second, region, mode, srgb)
            }
            "feComposite" -> {
                val first = resolveInput(node["in"], implicitInput) ?: return null
                val second = resolveInput(node["in2"], implicitInput) ?: return null
                val region = primitiveRegion(node, inputUnion(first, second), style)
                val opName = node["operator"] ?: "over"
                if (opName !in setOf("over", "in", "out", "atop", "xor", "lighter", "arithmetic")) return null
                val k1 = try { svgFilterNumber(node, "k1").toFloat() } catch (_: IllegalArgumentException) { return null }
                val k2 = try { svgFilterNumber(node, "k2").toFloat() } catch (_: IllegalArgumentException) { return null }
                val k3 = try { svgFilterNumber(node, "k3").toFloat() } catch (_: IllegalArgumentException) { return null }
                val k4 = try { svgFilterNumber(node, "k4").toFloat() } catch (_: IllegalArgumentException) { return null }
                PlatformFilterOp.Composite(first, second, region, opName, k1, k2, k3, k4, srgb)
            }
            "feMerge" -> {
                val layers = node.children.filter { it.name == "feMergeNode" }
                if (layers.isEmpty() || layers.size > 128) return null
                val inputs = IntArray(layers.size) { index ->
                    resolveInput(layers[index]["in"], implicitInput) ?: return null
                }
                val base = if (inputs.any { it < 0 }) surface else inputs.fold(FilterRect.EMPTY) { union, input ->
                    union.union(opRegions[input])
                }
                val region = primitiveRegion(node, base, style)
                estimatedWork += surfaceArea * layers.size.toLong()
                PlatformFilterOp.Merge(inputs, region, srgb)
            }
            "feMorphology" -> {
                val input = resolveInput(node["in"], implicitInput) ?: return null
                val region = primitiveRegion(node, inputRegion(input), style)
                val (rx, ry) = try { svgFilterPair(node, "radius", 0.0) } catch (_: IllegalArgumentException) { return null }
                if (rx <= 0.0 || ry <= 0.0) {
                    // An identity primitive still has a result name and an output clip.
                    PlatformFilterOp.Offset(input, region, 0f, 0f)
                } else {
                    val dilate = when (node["operator"]) {
                        null, "erode" -> false
                        "dilate" -> true
                        else -> return null
                    }
                    val px = floor(rx * unitX).toInt().coerceAtMost(surfaceWidth)
                    val py = floor(ry * unitY).toInt().coerceAtMost(surfaceHeight)
                    if (px > MAX_PLATFORM_BLUR_SIGMA.toInt() || py > MAX_PLATFORM_BLUR_SIGMA.toInt()) return null
                    estimatedWork += surfaceArea * 4L
                    PlatformFilterOp.Morphology(input, region, px, py, dilate, srgb)
                }
            }
            "feTurbulence" -> {
                val region = primitiveRegion(node, surface, style)
                val (freqX, freqY) = try { svgFilterPair(node, "baseFrequency", 0.0) } catch (_: IllegalArgumentException) { return null }
                if (freqX < 0.0 || freqY < 0.0) return null
                val octaveNum = try { svgFilterNumber(node, "numOctaves", 1.0) } catch (_: IllegalArgumentException) { return null }
                if (octaveNum < 0.0 || octaveNum != floor(octaveNum)) return null
                val octaves = octaveNum.toInt().coerceAtMost(16)
                val fractal = when (node["type"]) {
                    "fractalNoise" -> true
                    null, "turbulence" -> false
                    else -> return null
                }
                if (octaves == 0 || (freqX == 0.0 && freqY == 0.0) || unitX == 0.0 || unitY == 0.0) {
                    val solidArgb = if (octaves > 0 && fractal) {
                        val c = if (srgb) 128 else (svgLinearToSrgbChannel(0.5) * 255.0).roundToInt()
                        Color.argb(128, c, c, c)
                    } else 0
                    PlatformFilterOp.Flood(region, SvgFlood(solidArgb, 1.0))
                } else {
                    val stitch = when (node["stitchTiles"]) {
                        "stitch" -> true
                        null, "noStitch" -> false
                        else -> return null
                    }
                    val xAxis = try {
                        svgNoiseAxisSpec(freqX / unitX, region.left, region.right - region.left, originX, stitch)
                    } catch (_: IllegalArgumentException) {
                        return null
                    }
                    val yAxis = try {
                        svgNoiseAxisSpec(freqY / unitY, region.top, region.bottom - region.top, originY, stitch)
                    } catch (_: IllegalArgumentException) {
                        return null
                    }
                    val maxPeriod = 1L shl 20
                    if (xAxis.period > maxPeriod || yAxis.period > maxPeriod ||
                        abs(xAxis.wrap) > maxPeriod || abs(yAxis.wrap) > maxPeriod
                    ) return null
                    val seed = try { svgFilterNumber(node, "seed").toLong() } catch (_: IllegalArgumentException) { return null }
                    estimatedWork += surfaceArea * octaves.toLong() * 8L
                    PlatformFilterOp.Turbulence(
                        region = region,
                        scaleX = xAxis.scale.toFloat(),
                        scaleY = yAxis.scale.toFloat(),
                        originX = originX.toFloat(),
                        originY = originY.toFloat(),
                        periodX = xAxis.period.toInt(),
                        periodY = yAxis.period.toInt(),
                        wrapX = xAxis.wrap.toInt(),
                        wrapY = yAxis.wrap.toInt(),
                        octaves = octaves,
                        fractal = fractal,
                        seed = seed,
                        srgb = srgb,
                    )
                }
            }
            "feDisplacementMap" -> {
                val input = resolveInput(node["in"], implicitInput) ?: return null
                val map = resolveInput(node["in2"], implicitInput) ?: return null
                val region = primitiveRegion(node, inputUnion(input, map), style)
                val scale = try { svgFilterNumber(node, "scale") } catch (_: IllegalArgumentException) { return null }
                val xChannel = svgDisplacementChannel(node["xChannelSelector"]) ?: return null
                val yChannel = svgDisplacementChannel(node["yChannelSelector"]) ?: return null
                val sx = (scale * unitX).toFloat()
                val sy = (scale * unitY).toFloat()
                if (!sx.isFinite() || !sy.isFinite()) return null
                estimatedWork += surfaceArea * 4L
                val flood = ops.getOrNull(map) as? PlatformFilterOp.Flood
                PlatformFilterOp.DisplacementMap(input, map, region, sx, sy, xChannel, yChannel, srgb, flood)
            }
            "feConvolveMatrix" -> {
                val input = resolveInput(node["in"], implicitInput) ?: return null
                val region = primitiveRegion(node, inputRegion(input), style)
                val (ox, oy) = try { svgFilterPair(node, "order", 3.0) } catch (_: IllegalArgumentException) { return null }
                val orderX = ox.toInt()
                val orderY = oy.toInt()
                if (orderX !in 1..PLATFORM_CONVOLVE_MAX_ORDER || orderY !in 1..PLATFORM_CONVOLVE_MAX_ORDER ||
                    ox != orderX.toDouble() || oy != orderY.toDouble()
                ) return null
                val kernel = svgNumbers(node["kernelMatrix"])
                if (kernel.size != orderX * orderY) return null
                val tx = try { svgFilterNumber(node, "targetX", (orderX / 2).toDouble()) } catch (_: IllegalArgumentException) { return null }
                val ty = try { svgFilterNumber(node, "targetY", (orderY / 2).toDouble()) } catch (_: IllegalArgumentException) { return null }
                if (tx != floor(tx) || tx < 0 || tx >= orderX || ty != floor(ty) || ty < 0 || ty >= orderY) return null
                val rawDiv = try { svgFilterNumber(node, "divisor", 0.0) } catch (_: IllegalArgumentException) { return null }
                val divisor = rawDiv.takeUnless { it == 0.0 }
                    ?: kernel.sumOf(Float::toDouble).takeUnless { it == 0.0 }
                    ?: 1.0
                val bias = try { svgFilterNumber(node, "bias").toFloat() } catch (_: IllegalArgumentException) { return null }
                val edge = when (node["edgeMode"]) {
                    null, "duplicate" -> PlatformFilterEdgeMode.DUPLICATE
                    "none" -> PlatformFilterEdgeMode.NONE
                    "wrap" -> PlatformFilterEdgeMode.WRAP
                    else -> return null
                }
                val preserveAlpha = node["preserveAlpha"] == "true"
                val (dx, dy) = if (node["kernelUnitLength"] == null) 1f to 1f else {
                    val (ux, uy) = try { svgFilterPair(node, "kernelUnitLength", 1.0) } catch (_: IllegalArgumentException) { return null }
                    if (ux > 0.0 && uy > 0.0) (ux * unitX).toFloat() to (uy * unitY).toFloat() else 1f to 1f
                }
                if (!dx.isFinite() || !dy.isFinite() || !bias.isFinite()) return null
                val weights = FloatArray(PLATFORM_CONVOLVE_MAX_ORDER * PLATFORM_CONVOLVE_MAX_ORDER)
                for (y in 0 until orderY) {
                    for (x in 0 until orderX) {
                        weights[y * PLATFORM_CONVOLVE_MAX_ORDER + x] =
                            (kernel[kernel.lastIndex - y * orderX - x] / divisor).toFloat()
                    }
                }
                estimatedWork += surfaceArea * (orderX * orderY).toLong()
                PlatformFilterOp.ConvolveMatrix(
                    input = input,
                    region = region,
                    inputBounds = inputSamples(input),
                    orderX = orderX,
                    orderY = orderY,
                    weights = weights,
                    targetX = tx.toInt(),
                    targetY = ty.toInt(),
                    bias = bias,
                    dx = dx,
                    dy = dy,
                    edgeMode = edge,
                    preserveAlpha = preserveAlpha,
                    srgb = srgb,
                )
            }
            "feDiffuseLighting", "feSpecularLighting" -> {
                val input = resolveInput(node["in"], implicitInput) ?: return null
                val region = primitiveRegion(node, inputRegion(input), style)
                val light = node.children.firstOrNull {
                    it.name == "feDistantLight" || it.name == "fePointLight" || it.name == "feSpotLight"
                } ?: return null
                if (unitX == 0.0 || unitY == 0.0 || surfaceScaleX == 0.0 || surfaceScaleY == 0.0) return null
                val specular = node.name == "feSpecularLighting"
                val intensity = try {
                    svgFilterNumber(node, if (specular) "specularConstant" else "diffuseConstant", 1.0)
                } catch (_: IllegalArgumentException) {
                    return null
                }
                val exponent = if (specular) {
                    try { svgFilterNumber(node, "specularExponent", 1.0) } catch (_: IllegalArgumentException) { return null }
                } else 1.0
                if (intensity < 0.0 || exponent < 1.0 || !exponent.isFinite()) return null
                val height = try { svgFilterNumber(node, "surfaceScale", 1.0) } catch (_: IllegalArgumentException) { return null }
                val lightColorArgb = colorFor(style, "lighting-color") ?: -1
                val rawR = Color.red(lightColorArgb) / 255.0
                val rawG = Color.green(lightColorArgb) / 255.0
                val rawB = Color.blue(lightColorArgb) / 255.0
                val lr = if (srgb) rawR else svgSrgbToLinearChannel(rawR)
                val lg = if (srgb) rawG else svgSrgbToLinearChannel(rawG)
                val lb = if (srgb) rawB else svgSrgbToLinearChannel(rawB)
                val (dx, dy) = if (node["kernelUnitLength"] == null) 1.0 to 1.0 else {
                    val (ux, uy) = try { svgFilterPair(node, "kernelUnitLength", 1.0) } catch (_: IllegalArgumentException) { return null }
                    if (ux > 0.0 && uy > 0.0) ux * unitX to uy * unitY else 1.0 to 1.0
                }
                val coordScaleX = unitX / surfaceScaleX
                val coordScaleY = unitY / surfaceScaleY
                val lightType: Int
                val lightX: Double
                val lightY: Double
                val lightZ: Double
                var axisX = 0.0
                var axisY = 0.0
                var axisZ = 0.0
                var spotCutoff = 0.0
                var spotExponent = 1.0
                when (light.name) {
                    "feDistantLight" -> {
                        lightType = PLATFORM_LIGHT_DISTANT
                        val az = (try { svgFilterNumber(light, "azimuth") } catch (_: IllegalArgumentException) { return null }) % 360.0 * PI / 180.0
                        val el = (try { svgFilterNumber(light, "elevation") } catch (_: IllegalArgumentException) { return null }) % 360.0 * PI / 180.0
                        lightX = cos(az) * cos(el)
                        lightY = sin(az) * cos(el)
                        lightZ = sin(el)
                    }
                    "fePointLight" -> {
                        lightType = PLATFORM_LIGHT_POINT
                        lightX = try { svgFilterNumber(light, "x") } catch (_: IllegalArgumentException) { return null } * coordScaleX
                        lightY = try { svgFilterNumber(light, "y") } catch (_: IllegalArgumentException) { return null } * coordScaleY
                        lightZ = try { svgFilterNumber(light, "z") } catch (_: IllegalArgumentException) { return null } * zScale
                    }
                    else -> {
                        lightType = PLATFORM_LIGHT_SPOT
                        lightX = try { svgFilterNumber(light, "x") } catch (_: IllegalArgumentException) { return null } * coordScaleX
                        lightY = try { svgFilterNumber(light, "y") } catch (_: IllegalArgumentException) { return null } * coordScaleY
                        lightZ = try { svgFilterNumber(light, "z") } catch (_: IllegalArgumentException) { return null } * zScale
                        val rawAx = try { svgFilterNumber(light, "pointsAtX") } catch (_: IllegalArgumentException) { return null } * coordScaleX - lightX
                        val rawAy = try { svgFilterNumber(light, "pointsAtY") } catch (_: IllegalArgumentException) { return null } * coordScaleY - lightY
                        val rawAz = try { svgFilterNumber(light, "pointsAtZ") } catch (_: IllegalArgumentException) { return null } * zScale - lightZ
                        val axLen = sqrt(rawAx * rawAx + rawAy * rawAy + rawAz * rawAz)
                        if (axLen > 0.0) {
                            axisX = rawAx / axLen
                            axisY = rawAy / axLen
                            axisZ = rawAz / axLen
                        }
                        spotCutoff = if (light["limitingConeAngle"] == null) 0.0 else {
                            val cone = (try { svgFilterNumber(light, "limitingConeAngle") } catch (_: IllegalArgumentException) { return null }) % 360.0 * PI / 180.0
                            max(0.0, cos(cone))
                        }
                        spotExponent = try { svgFilterNumber(light, "specularExponent", 1.0) } catch (_: IllegalArgumentException) { return null }
                    }
                }
                estimatedWork += surfaceArea * 12L
                PlatformFilterOp.Lighting(
                    input = input,
                    region = region,
                    inputBounds = inputSamples(input),
                    specular = specular,
                    lightType = lightType,
                    intensity = intensity.toFloat(),
                    exponent = exponent.toFloat(),
                    surfaceScale = height.toFloat(),
                    lightColorR = lr.toFloat(),
                    lightColorG = lg.toFloat(),
                    lightColorB = lb.toFloat(),
                    dx = dx.toFloat(),
                    dy = dy.toFloat(),
                    surfaceScaleX = surfaceScaleX.toFloat(),
                    surfaceScaleY = surfaceScaleY.toFloat(),
                    originX = originX.toFloat(),
                    originY = originY.toFloat(),
                    lightX = lightX.toFloat(),
                    lightY = lightY.toFloat(),
                    lightZ = lightZ.toFloat(),
                    axisX = axisX.toFloat(),
                    axisY = axisY.toFloat(),
                    axisZ = axisZ.toFloat(),
                    spotCutoff = spotCutoff.toFloat(),
                    spotExponent = spotExponent.toFloat(),
                    srgb = srgb,
                )
            }
            "feTile" -> {
                // The runtime shader only represents integer subregions. Fractional or clipped
                // periods, including those inherited through another result, need the CPU grid.
                val input = resolveInput(node["in"], implicitInput) ?: return null
                if (inputRegion(input).declared != null) return null
                val tileRect = inputSamples(input)
                val region = primitiveRegion(node, surface, style)
                PlatformFilterOp.Tile(input, tileRect, region)
            }
            // Fall back to CPU reference for feImage (arbitrary external bitmap or SVG fragment reference).
            else -> return null
        }

        if (op.region.right <= op.region.left || op.region.bottom <= op.region.top) return null
        val index = ops.size
        ops.add(op)
        implicitInput = index
        node["result"]?.trim()?.takeIf(String::isNotEmpty)?.let { names[it] = index }
        estimatedWork += surfaceArea
    }

    if (ops.isEmpty()) return null
    return PlatformSvgFilterGraph(surfaceWidth, surfaceHeight, surfaceRect, ops, ops.lastIndex, estimatedWork)
}

private fun svgFilterBlendMode(mode: String): BlendMode? = when (mode) {
    "normal" -> BlendMode.SRC_OVER
    "multiply" -> BlendMode.MULTIPLY
    "screen" -> BlendMode.SCREEN
    "overlay" -> BlendMode.OVERLAY
    "darken" -> BlendMode.DARKEN
    "lighten" -> BlendMode.LIGHTEN
    "color-dodge" -> BlendMode.COLOR_DODGE
    "color-burn" -> BlendMode.COLOR_BURN
    "hard-light" -> BlendMode.HARD_LIGHT
    "soft-light" -> BlendMode.SOFT_LIGHT
    "difference" -> BlendMode.DIFFERENCE
    "exclusion" -> BlendMode.EXCLUSION
    "hue" -> BlendMode.HUE
    "saturation" -> BlendMode.SATURATION
    "color" -> BlendMode.COLOR
    "luminosity" -> BlendMode.LUMINOSITY
    else -> null
}

/** Accelerates CSS filter function lists on an offscreen [Bitmap]; returns null to fall back to CPU [SvgFilter]. */
internal expect fun tryPlatformCssFilter(
    functions: List<CssFilter.Function>,
    source: Bitmap,
    unitX: Float,
    unitY: Float,
    budget: SvgFilterBudget,
): Bitmap?

/** Accelerates an SVG filter graph on an offscreen [Bitmap]; returns null to fall back to CPU [SvgFilter]. */
internal expect fun tryPlatformSvgFilter(
    graph: PlatformSvgFilterGraph,
    source: Bitmap,
    budget: SvgFilterBudget,
): Bitmap?

/**
 * Draws [drawSource] with CSS filter [functions] directly on a hardware-accelerated [Canvas]
 * without allocating an intermediate offscreen [Bitmap]. Returns false to fall back.
 */
internal expect fun tryDrawWithPlatformCssFilter(
    canvas: Canvas,
    region: RectF,
    functions: List<CssFilter.Function>,
    alpha: Float,
    blend: BlendMode?,
    budget: SvgFilterBudget,
    drawSource: (Canvas, Matrix?) -> Unit,
): Boolean

/**
 * Draws [drawSource] with an SVG filter [graph] directly on a hardware-accelerated [Canvas]
 * without allocating an intermediate offscreen [Bitmap]. Returns false to fall back.
 */
internal expect fun tryDrawWithPlatformSvgFilter(
    canvas: Canvas,
    region: RectF,
    graph: PlatformSvgFilterGraph,
    scaleX: Float,
    scaleY: Float,
    alpha: Float,
    blend: BlendMode?,
    budget: SvgFilterBudget,
    drawSource: (Canvas, Matrix?) -> Unit,
): Boolean
