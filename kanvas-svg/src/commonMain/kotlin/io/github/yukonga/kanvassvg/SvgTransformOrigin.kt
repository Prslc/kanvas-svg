package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Matrix
import io.github.yukonga.kanvassvg.graphics.RectF

internal fun elementTransform(
    node: SvgNode,
    style: SvgStyle,
    viewport: SvgViewport,
    shapeResolver: ((String) -> ResolvedMotionPath?)? = null,
    xmlTransform: String? = node["transform"],
    simpleTransformCache: MutableMap<String, Matrix>? = null,
    bounds: (Boolean) -> RectF?,
): Matrix? {
    val translate = style["translate"]?.takeUnless { it.equals("none", true) }
    val rotate = style["rotate"]?.takeUnless { it.equals("none", true) }
    val scale = style["scale"]?.takeUnless { it.equals("none", true) }
    val hasMotionPath = style.hasActiveMotionPath()
    val value = (style["transform"] ?: xmlTransform)?.takeUnless { it.equals("none", true) }
    if (translate == null && rotate == null && scale == null && !hasMotionPath && value == null) return null
    if (value != null && isSvgTransformReference(value)) return null

    val boxKeyword = style["transform-box"]?.lowercase()
    val explicitElementBox = boxKeyword == "fill-box" || boxKeyword == "content-box" ||
        boxKeyword == "stroke-box" || boxKeyword == "border-box"

    val originRaw = style["transform-origin"]
    if (simpleTransformCache != null && translate == null && rotate == null && scale == null &&
        !hasMotionPath && originRaw == null && !explicitElementBox && value != null &&
        isPureNumericTransform(value)
    ) {
        return simpleTransformCache.getOrPut(value) {
            svgTransform(value, 16f, 0f, viewport) { 0f }
        }
    }
    val origin = originRaw?.let(::svgTransformOrigin)
    val font = svgLength(style["font-size"], 16f, 16f)
    val depth = origin?.z?.let { svgLength(it, 0f, fontSize = font, viewport = viewport) } ?: 0f

    var cachedFillBounds: RectF? = null
    var fillBoundsQueried = false
    var cachedStrokeBounds: RectF? = null
    var strokeBoundsQueried = false

    fun fillBounds(): RectF? {
        if (!fillBoundsQueried) {
            fillBoundsQueried = true
            cachedFillBounds = bounds(false)
        }
        return cachedFillBounds
    }

    fun strokeBounds(): RectF? {
        if (!strokeBoundsQueried) {
            strokeBoundsQueried = true
            cachedStrokeBounds = bounds(true)
        }
        return cachedStrokeBounds
    }

    val transformRefBox by lazy {
        when (boxKeyword) {
            "fill-box", "content-box" -> fillBounds()
            "stroke-box", "border-box" -> strokeBounds()
            else -> viewport.transformReferenceBox()
        }
    }

    val originX: Float
    val originY: Float
    if (origin == null && !explicitElementBox) {
        originX = 0f
        originY = 0f
    } else {
        val ref = transformRefBox
        if (ref == null) {
            originX = 0f
            originY = 0f
        } else {
            originX = ref.left + (origin?.let { svgLength(it.x, ref.width(), fontSize = font, viewport = viewport) } ?: 0f)
            originY = ref.top + (origin?.let { svgLength(it.y, ref.height(), fontSize = font, viewport = viewport) } ?: 0f)
        }
    }

    // CSS Transforms 2 §7 + CSS Motion Path 1 §2:
    // CTM = Translate(ox, oy) * Translate_prop * Rotate_prop * Scale_prop * Offset_transform * Transform_prop * Translate(-ox, -oy)
    val outerStr = combineTransformList(translate, rotate, scale, null)
    val outerMatrix = outerStr?.let { str ->
        svgTransform(str, font, depth, viewport) { vertical ->
            val ref = transformRefBox
            (if (vertical) ref?.height() else ref?.width()) ?: 0f
        }
    }
    val offsetMatrix = if (hasMotionPath) {
        computeMotionPathMatrix(
            node = node,
            style = style,
            viewport = viewport,
            fontSize = font,
            originX = originX,
            originY = originY,
            elementBox = { if (node.isXhtml) strokeBounds() ?: fillBounds() else fillBounds() },
            coordBoxBounds = { coordKey ->
                when (coordKey) {
                    "fill-box", "content-box" -> fillBounds()
                    "stroke-box", "border-box", "padding-box", "margin-box" -> strokeBounds() ?: fillBounds()
                    else -> viewport.transformReferenceBox()
                }
            },
            shapeResolver = shapeResolver,
        )
    } else null
    val innerMatrix = value?.let { str ->
        svgTransform(str, font, depth, viewport) { vertical ->
            val ref = transformRefBox
            (if (vertical) ref?.height() else ref?.width()) ?: 0f
        }
    }

    if (outerMatrix == null && offsetMatrix == null && innerMatrix == null) return null

    val result = Matrix()
    if (originX != 0f || originY != 0f) {
        result.setTranslate(originX, originY)
    }
    if (outerMatrix != null) result.preConcat(outerMatrix)
    if (offsetMatrix != null) result.preConcat(offsetMatrix)
    if (innerMatrix != null) result.preConcat(innerMatrix)
    if (originX != 0f || originY != 0f) {
        result.preTranslate(-originX, -originY)
    }
    return result
}

internal fun svgPaintServerTransform(value: String?, style: SvgStyle, units: SvgViewport): Matrix? {
    if (value == null || value.equals("none", true)) return Matrix()
    if (isSvgTransformReference(value)) return null
    // CSS Transforms §5: the gradientUnits/patternUnits coordinate system defines the reference box.
    val transform = styleTransform(value, style, units, applyBoxOriginWhenOmitted = false) { units.transformReferenceBox() }
    return transform.takeIf { it.invert(Matrix()) }
}

private fun isPureNumericTransform(value: String): Boolean {
    // Rejects percentages and CSS length units that depend on fontSize, viewport, or element box.
    var inParens = false
    for (i in value.indices) {
        val c = value[i]
        when {
            c == '(' -> {
                if (inParens) return false // Nested math expression like calc(...)
                inParens = true
            }
            c == ')' -> inParens = false
            inParens && (c == '%' || (c in 'a'..'z' || c in 'A'..'Z') && c != 'e' && c != 'E') -> {
                // Conservatively reject all unit suffixes (lengths and angles); only bare numbers and scientific notation hit the cache.
                return false
            }
        }
    }
    return true
}

private fun SvgViewport.transformReferenceBox() = RectF(left, top, left + width, top + height)

private inline fun styleTransform(
    value: String,
    style: SvgStyle,
    viewport: SvgViewport,
    applyBoxOriginWhenOmitted: Boolean,
    crossinline box: () -> RectF?,
): Matrix {
    val origin = style["transform-origin"]?.let(::svgTransformOrigin)
    val reference by lazy { box() }
    val font = svgLength(style["font-size"], 16f, 16f)
    val depth = origin?.z?.let { svgLength(it, 0f, fontSize = font, viewport = viewport) } ?: 0f
    val matrix = svgTransform(value, font, depth, viewport) { vertical ->
        val box = reference
        (if (vertical) box?.height() else box?.width()) ?: 0f
    }
    if (origin == null && !applyBoxOriginWhenOmitted) return matrix
    val box = reference ?: return matrix
    val x = box.left + (origin?.let { svgLength(it.x, box.width(), fontSize = font, viewport = viewport) } ?: 0f)
    val y = box.top + (origin?.let { svgLength(it.y, box.height(), fontSize = font, viewport = viewport) } ?: 0f)
    if (x == 0f && y == 0f) return matrix
    matrix.preTranslate(-x, -y)
    matrix.postTranslate(x, y)
    return matrix
}

// CSS Transforms Level 2 §2: translate -> rotate -> scale -> transform.
private fun combineTransformList(
    translate: String?,
    rotate: String?,
    scale: String?,
    transform: String?,
): String? {
    if (translate == null && rotate == null && scale == null) return transform
    return buildString {
        translate?.let(::translateToFunction)?.let { append(it) }
        rotate?.let(::rotateToFunction)?.let {
            if (isNotEmpty()) append(' ')
            append(it)
        }
        scale?.let(::scaleToFunction)?.let {
            if (isNotEmpty()) append(' ')
            append(it)
        }
        if (transform != null) {
            if (isNotEmpty()) append(' ')
            append(transform)
        }
    }.takeIf { it.isNotEmpty() }
}

internal fun validCssTranslate(value: String): Boolean =
    value.equals("none", true) || translateToFunction(value) != null

internal fun validCssRotate(value: String): Boolean =
    value.equals("none", true) || rotateToFunction(value) != null

internal fun validCssScale(value: String): Boolean =
    value.equals("none", true) || scaleToFunction(value) != null

private fun translateToFunction(value: String): String? {
    val tokens = splitTransformTokens(value, limit = 4) ?: return null
    if (tokens.size !in 1..3) return null
    if (!validGeometryLength(tokens[0], nonNegative = false, cssUnits = true)) return null
    if (tokens.size >= 2 && !validGeometryLength(tokens[1], nonNegative = false, cssUnits = true)) return null
    if (tokens.size == 3) {
        val z = tokens[2]
        if ('%' in z || !validGeometryLength(z, nonNegative = false, cssUnits = true)) return null
        return "translate3d(${tokens[0]}, ${tokens[1]}, $z)"
    }
    val y = tokens.getOrNull(1) ?: "0px"
    return "translate(${tokens[0]}, $y)"
}

private fun rotateToFunction(value: String): String? {
    val tokens = splitTransformTokens(value, limit = 5) ?: return null
    return when (tokens.size) {
        1 -> {
            val angle = tokens[0].takeIf(::validCssAngle) ?: return null
            "rotate($angle)"
        }
        2 -> {
            val axisFirst = tokens[0].lowercase()
            val axisLast = tokens[1].lowercase()
            val (axis, angle) = when {
                axisFirst in rotateAxes && validCssAngle(tokens[1]) -> axisFirst to tokens[1]
                axisLast in rotateAxes && validCssAngle(tokens[0]) -> axisLast to tokens[0]
                else -> return null
            }
            when (axis) {
                "x" -> "rotateX($angle)"
                "y" -> "rotateY($angle)"
                else -> "rotateZ($angle)"
            }
        }
        4 -> {
            val angleFirst = validCssAngle(tokens[0])
            val angleLast = validCssAngle(tokens[3])
            val (x, y, z, angle) = when {
                angleLast -> listOf(tokens[0], tokens[1], tokens[2], tokens[3])
                angleFirst -> listOf(tokens[1], tokens[2], tokens[3], tokens[0])
                else -> return null
            }
            if (!validTransformNumber(x) || !validTransformNumber(y) || !validTransformNumber(z)) return null
            "rotate3d($x, $y, $z, $angle)"
        }
        else -> null
    }
}

private fun scaleToFunction(value: String): String? {
    val tokens = splitTransformTokens(value, limit = 4) ?: return null
    if (tokens.size !in 1..3) return null
    if (!tokens.all(::validScaleComponent)) return null
    return when (tokens.size) {
        1 -> "scale(${tokens[0]})"
        2 -> "scale(${tokens[0]}, ${tokens[1]})"
        else -> "scale3d(${tokens[0]}, ${tokens[1]}, ${tokens[2]})"
    }
}

private val rotateAxes = setOf("x", "y", "z")
private val originKeywords = setOf("left", "center", "right", "top", "bottom")

private fun validCssAngle(token: String): Boolean =
    cssNumericValue(token) == null && cssAngleDegrees(token, normalize = false) != null

private fun validTransformNumber(token: String): Boolean =
    cssNumericValue(token) != null || (token.endsWith(')') && cssNumberMath(token) != null)

private fun validScaleComponent(token: String): Boolean = when {
    token.endsWith(')') -> cssNumberMath(token) != null ||
        cssDimensionMath(token) { v, u -> if (u == "%") v / 100.0 else null } != null
    token.endsWith('%') -> cssNumericValue(token.dropLast(1)) != null
    else -> cssNumericValue(token) != null
}

private fun splitTransformTokens(value: String, limit: Int): List<String>? {
    val tokens = ArrayList<String>(minOf(limit, 4))
    var index = 0
    while (index < value.length) {
        while (index < value.length && value[index].isTransformSpace()) index++
        if (index >= value.length) break
        if (tokens.size >= limit) return null
        val start = index
        var depth = 0
        while (index < value.length) {
            val ch = value[index]
            if (depth == 0 && ch.isTransformSpace()) break
            when (ch) {
                '(' -> depth++
                ')' -> if (--depth < 0) return null
            }
            index++
        }
        if (depth != 0) return null
        tokens.add(value.substring(start, index))
    }
    return tokens.takeIf { it.isNotEmpty() }
}

private fun Char.isTransformSpace() = this == ' ' || this == '\t' || this == '\r' || this == '\n' || this == '\u000c'

internal class SvgTransformOrigin(val x: String, val y: String, val z: String?)

internal fun svgTransformOrigin(value: String): SvgTransformOrigin? {
    val tokens = splitTransformTokens(value.lowercase(), limit = 4) ?: return null
    if (tokens.size > 3) return null
    val first = tokens[0]
    val second = tokens.getOrNull(1) ?: "center"
    val z = tokens.getOrNull(2)
    if (z != null && ('%' in z || !validGeometryLength(z, nonNegative = false, cssUnits = true))) return null
    val swap = first == "top" || first == "bottom" || second == "left" || second == "right"
    // CSS Transforms 1 §3: two values can be reordered only when both are keywords.
    if (swap && tokens.size >= 2 && (first !in originKeywords || second !in originKeywords)) return null
    val x = originCoordinate(if (swap) second else first, "left", "right") ?: return null
    val y = originCoordinate(if (swap) first else second, "top", "bottom") ?: return null
    return SvgTransformOrigin(x, y, z)
}

private fun originCoordinate(token: String, start: String, end: String): String? = when (token) {
    start -> "0%"
    "center" -> "50%"
    end -> "100%"
    else -> token.takeIf { validGeometryLength(it, nonNegative = false, cssUnits = true) }
}
