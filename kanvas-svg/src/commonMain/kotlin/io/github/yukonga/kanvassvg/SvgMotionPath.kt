package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Matrix
import io.github.yukonga.kanvassvg.graphics.Path
import io.github.yukonga.kanvassvg.graphics.PathSample
import io.github.yukonga.kanvassvg.graphics.RectF
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

internal val cssMotionPathDefaults = mapOf(
    "offset-path" to "none",
    "offset-distance" to "0px",
    "offset-rotate" to "auto",
    "offset-anchor" to "auto",
    "offset-position" to "normal",
)

internal val cssMotionPathProperties = listOf(
    "offset-position",
    "offset-path",
    "offset-distance",
    "offset-rotate",
    "offset-anchor",
)

private val motionPathCoordBoxes = setOf(
    "border-box", "padding-box", "content-box", "margin-box", "fill-box", "stroke-box", "view-box",
)

private val raySizeKeywords = setOf(
    "closest-side", "closest-corner", "farthest-side", "farthest-corner", "sides",
)

internal class ResolvedMotionPath(
    val path: Path,
    val closedLoop: Boolean,
    val authorPathLength: Double? = null,
)

internal fun SvgStyle.hasActiveMotionPath(): Boolean {
    if (this["offset-path"]?.let { !it.equals("none", ignoreCase = true) } == true) return true
    val pos = this["offset-position"]?.trim()?.lowercase()
    return pos != null && pos != "normal" && pos != "auto"
}

internal fun validMotionPathProperty(property: String, value: String): Boolean = when (property) {
    "offset-path" -> validCssOffsetPath(value)
    "offset-distance" -> validGeometryLength(value, nonNegative = false, cssUnits = true)
    "offset-rotate" -> parseCssOffsetRotate(value) != null
    "offset-anchor" -> value.equals("auto", ignoreCase = true) || cssObjectPosition(value) != null
    "offset-position" -> value.equals("normal", ignoreCase = true) ||
        value.equals("auto", ignoreCase = true) || cssObjectPosition(value) != null
    else -> false
}

internal fun validCssOffsetPath(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.equals("none", ignoreCase = true)) return true
    if (trimmed.lowercase() in motionPathCoordBoxes) return true
    if (trimmed.startsWith("url(", ignoreCase = true)) {
        val urlPart = extractLeadingUrlToken(trimmed) ?: return false
        if (svgUrlHref(urlPart) == null) return false
        val rest = trimmed.substring(urlPart.length).trim()
        return rest.isEmpty() || rest.lowercase() in motionPathCoordBoxes
    }
    if (parseCssRay(trimmed) != null) return true
    return SvgClipShape.parse(trimmed)?.valid() == true
}

internal class CssOffsetRotate(val auto: Boolean, val angleDegrees: Float)

internal fun parseCssOffsetRotate(value: String): CssOffsetRotate? {
    val tokens = maskTokens(value)
    if (tokens.size !in 1..2) return null
    var autoKeyword: String? = null
    var angleToken: String? = null
    for (token in tokens) {
        when (token) {
            "auto", "reverse" -> {
                if (autoKeyword != null) return null
                autoKeyword = token
            }
            else -> {
                if (angleToken != null) return null
                angleToken = token
            }
        }
    }
    val parsedAngle = if (angleToken != null) {
        if (cssNumericValue(angleToken) != null) return null
        cssAngleDegrees(angleToken, normalize = false)?.takeIf(Double::isFinite)?.toFloat() ?: return null
    } else 0f
    val auto = autoKeyword != null
    val reverseOffset = if (autoKeyword == "reverse") 180f else 0f
    return CssOffsetRotate(auto = auto, angleDegrees = reverseOffset + parsedAngle)
}

private class CssRaySpec(
    val angleDegrees: Float,
    val size: String,
    val contain: Boolean,
    val atPosition: String?,
    val coordBox: String?,
)

private fun parseCssRay(value: String): CssRaySpec? {
    val cursor = CssCursor(value)
    cursor.skipSpace()
    var leadingBox: String? = null
    val firstIdent = cursor.name()?.lowercase() ?: return null
    val funcName = if (firstIdent in motionPathCoordBoxes) {
        leadingBox = firstIdent
        cursor.skipSpace()
        if (cursor.ended) return null
        cursor.name()?.lowercase() ?: return null
    } else firstIdent
    if (funcName != "ray" || cursor.take() != '(') return null
    val body = cursor.until(")")
    if (cursor.take() != ')') return null
    cursor.skipSpace()
    var trailingBox: String? = null
    if (!cursor.ended) {
        if (leadingBox != null) return null
        trailingBox = cursor.name()?.lowercase() ?: return null
        if (trailingBox !in motionPathCoordBoxes) return null
        cursor.skipSpace()
        if (!cursor.ended) return null
    }
    val tokens = maskTokens(body)
    if (tokens.isEmpty()) return null
    val atIndex = tokens.indexOf("at")
    val headEnd = if (atIndex < 0) tokens.size else atIndex
    if (headEnd !in 1..3) return null
    var angle: Float? = null
    var size: String? = null
    var contain = false
    for (i in 0 until headEnd) {
        val tok = tokens[i]
        when {
            tok == "contain" -> {
                if (contain) return null
                contain = true
            }
            tok in raySizeKeywords -> {
                if (size != null) return null
                size = tok
            }
            else -> {
                if (angle != null || cssNumericValue(tok) != null) return null
                val deg = cssAngleDegrees(tok, normalize = false)?.takeIf(Double::isFinite)?.toFloat() ?: return null
                angle = deg
            }
        }
    }
    val resolvedAngle = angle ?: return null
    val positionStr = if (atIndex >= 0) {
        if (atIndex + 1 >= tokens.size) return null
        val posTokens = tokens.subList(atIndex + 1, tokens.size)
        if (maskPosition(posTokens, cssUnits = true) == null) return null
        posTokens.joinToString(" ")
    } else null
    return CssRaySpec(
        angleDegrees = resolvedAngle,
        size = size ?: "closest-side",
        contain = contain,
        atPosition = positionStr,
        coordBox = leadingBox ?: trailingBox,
    )
}

/**
 * Expands the CSS Motion Path 1 §2.6 `offset` shorthand:
 * `[ <'offset-position'>? [ <'offset-path'> [ <'offset-distance'> || <'offset-rotate'> ]? ]? ]! [ / <'offset-anchor'> ]?`
 */
internal fun parseCssOffsetShorthand(value: String): Map<String, String>? {
    val slashIndex = findTopLevelSlash(value)
    val mainPart = if (slashIndex < 0) value.trim() else value.substring(0, slashIndex).trim()
    val anchorPart = if (slashIndex < 0) null else value.substring(slashIndex + 1).trim()
    if (mainPart.isEmpty()) return null
    val resolvedAnchor = if (anchorPart != null) {
        if (anchorPart.isEmpty() || !validMotionPathProperty("offset-anchor", anchorPart)) return null
        anchorPart
    } else "auto"

    val tokens = tokenizeOffsetMain(mainPart) ?: return null
    if (tokens.isEmpty()) return null

    // Find whether an <offset-path> starts in tokens, and at what index.
    // Try matching <offset-position> prefix of length 0..min(4, tokens.size) followed by optional <offset-path> + tail.
    val maxPosLen = minOf(4, tokens.size)
    for (posLen in 0..maxPosLen) {
        val posValue = if (posLen == 0) null else {
            val candidate = tokens.subList(0, posLen).joinToString(" ")
            if (!validMotionPathProperty("offset-position", candidate)) continue
            candidate
        }
        if (posLen == tokens.size) {
            return mapOf(
                "offset-position" to requireNotNull(posValue),
                "offset-path" to "none",
                "offset-distance" to "0px",
                "offset-rotate" to "auto",
                "offset-anchor" to resolvedAnchor,
            )
        }
        // Try path spanning 1..3 tokens (e.g. `<coord-box>`, `<shape>`, `<coord-box> <shape>`, `<shape> <coord-box>`)
        val maxPathLen = minOf(2, tokens.size - posLen)
        for (pathLen in maxPathLen downTo 1) {
            val pathCandidate = tokens.subList(posLen, posLen + pathLen).joinToString(" ")
            if (!validCssOffsetPath(pathCandidate)) continue
            val tail = tokens.subList(posLen + pathLen, tokens.size)
            val tailParsed = parseOffsetTail(tail) ?: continue
            return mapOf(
                "offset-position" to (posValue ?: "normal"),
                "offset-path" to pathCandidate,
                "offset-distance" to (tailParsed.first ?: "0px"),
                "offset-rotate" to (tailParsed.second ?: "auto"),
                "offset-anchor" to resolvedAnchor,
            )
        }
    }
    return null
}

private fun parseOffsetTail(tail: List<String>): Pair<String?, String?>? {
    if (tail.isEmpty()) return null to null
    if (tail.size > 3) return null
    // Tail is `<offset-distance> || <offset-rotate>` where distance is 1 token and rotate is 1..2 tokens.
    when (tail.size) {
        1 -> {
            val t = tail[0]
            if (validGeometryLength(t, nonNegative = false, cssUnits = true)) return t to null
            if (parseCssOffsetRotate(t) != null) return null to t
            return null
        }
        2 -> {
            val bothRotate = tail.joinToString(" ")
            if (parseCssOffsetRotate(bothRotate) != null) return null to bothRotate
            if (validGeometryLength(tail[0], nonNegative = false, cssUnits = true) && parseCssOffsetRotate(tail[1]) != null) {
                return tail[0] to tail[1]
            }
            if (parseCssOffsetRotate(tail[0]) != null && validGeometryLength(tail[1], nonNegative = false, cssUnits = true)) {
                return tail[1] to tail[0]
            }
            return null
        }
        3 -> {
            val rotLast = "${tail[1]} ${tail[2]}"
            if (validGeometryLength(tail[0], nonNegative = false, cssUnits = true) && parseCssOffsetRotate(rotLast) != null) {
                return tail[0] to rotLast
            }
            val rotFirst = "${tail[0]} ${tail[1]}"
            if (parseCssOffsetRotate(rotFirst) != null && validGeometryLength(tail[2], nonNegative = false, cssUnits = true)) {
                return tail[2] to rotFirst
            }
            return null
        }
        else -> return null
    }
}

private fun findTopLevelSlash(source: String): Int {
    val cursor = CssCursor(source)
    while (!cursor.ended) {
        val before = cursor.position
        cursor.until("/")
        if (cursor.ended) return -1
        val slashPos = cursor.position
        cursor.take()
        // Check there is no second top-level slash.
        val restStart = cursor.position
        cursor.until("/")
        return if (cursor.ended) slashPos else -2
    }
    return -1
}

private fun tokenizeOffsetMain(source: String): List<String>? {
    if (findTopLevelSlash(source) == -2) return null
    val cursor = CssCursor(source)
    val tokens = ArrayList<String>(8)
    while (!cursor.ended) {
        cursor.skipSpace()
        if (cursor.ended) break
        if (tokens.size >= 12) return null
        val start = cursor.position
        var quote: Char? = null
        var parens = 0
        while (!cursor.ended) {
            val ch = cursor.peek() ?: break
            if (quote == null && parens == 0 && (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '\u000c')) {
                break
            }
            cursor.take()
            if (quote != null) {
                if (ch == '\\' && !cursor.ended) cursor.take()
                else if (ch == quote) quote = null
            } else {
                when (ch) {
                    '\'', '"' -> quote = ch
                    '(' -> parens++
                    ')' -> if (--parens < 0) return null
                }
            }
        }
        if (quote != null || parens != 0) return null
        if (cursor.position > start) {
            tokens.add(source.substring(start, cursor.position))
        }
    }
    return tokens
}

/**
 * Computes the CSS Motion Path 1 §2 offset transform matrix around `transform-origin = (originX, originY)`.
 *
 * Returns `Translate(px - originX, py - originY) * Rotate(theta) * Translate(originX - anchorX, originY - anchorY)`,
 * so that within `Translate(originX, originY) * T * R * S * Offset * Transform * Translate(-originX, -originY)`,
 * the resolved anchor `(anchorX, anchorY)` lands at `(px, py)` and rotates by `theta`.
 */
internal fun computeMotionPathMatrix(
    node: SvgNode,
    style: SvgStyle,
    viewport: SvgViewport,
    fontSize: Float,
    originX: Float,
    originY: Float,
    elementBox: () -> RectF?,
    coordBoxBounds: (String) -> RectF?,
    shapeResolver: ((String) -> ResolvedMotionPath?)?,
): Matrix? {
    val rawPath = style["offset-path"]?.trim() ?: "none"
    val rawAnchor = style["offset-anchor"]?.trim()
    val anchorX: Float
    val anchorY: Float
    if (rawAnchor == null || rawAnchor.equals("auto", ignoreCase = true)) {
        anchorX = originX
        anchorY = originY
    } else {
        val pos = cssObjectPosition(rawAnchor)
        val box = elementBox()
        if (pos == null || box == null) {
            anchorX = originX
            anchorY = originY
        } else {
            anchorX = box.left + pos.left(box.width(), fontSize, viewport)
            anchorY = box.top + pos.top(box.height(), fontSize, viewport)
        }
    }

    // CSS Motion Path 1 §2.5: explicit `offset-position` translates the anchor even when `offset-path: none`.
    if (rawPath.equals("none", ignoreCase = true)) {
        val posRaw = style["offset-position"]?.trim() ?: return null
        if (posRaw.equals("normal", true) || posRaw.equals("auto", true)) return null
        val pos = cssObjectPosition(posRaw) ?: return null
        val ref = coordBoxBounds(if (node.isXhtml) "border-box" else "view-box") ?: return null
        val px = ref.left + pos.left(ref.width(), fontSize, viewport)
        val py = ref.top + pos.top(ref.height(), fontSize, viewport)
        return Matrix().apply { setTranslate(px - anchorX, py - anchorY) }
    }

    val sample = sampleOffsetPath(
        node = node,
        rawPath = rawPath,
        style = style,
        viewport = viewport,
        fontSize = fontSize,
        anchorX = anchorX,
        anchorY = anchorY,
        elementBox = elementBox,
        coordBoxBounds = coordBoxBounds,
        shapeResolver = shapeResolver,
    ) ?: return null

    val rotateSpec = style["offset-rotate"]?.let(::parseCssOffsetRotate) ?: CssOffsetRotate(auto = true, angleDegrees = 0f)
    val theta = (if (rotateSpec.auto) sample.tangentDegrees else 0f) + rotateSpec.angleDegrees

    val matrix = Matrix()
    matrix.setTranslate(sample.x - originX, sample.y - originY)
    if (theta != 0f) matrix.preRotate(theta)
    if (originX != anchorX || originY != anchorY) {
        matrix.preTranslate(originX - anchorX, originY - anchorY)
    }
    return matrix
}

private fun sampleOffsetPath(
    node: SvgNode,
    rawPath: String,
    style: SvgStyle,
    viewport: SvgViewport,
    fontSize: Float,
    anchorX: Float,
    anchorY: Float,
    elementBox: () -> RectF?,
    coordBoxBounds: (String) -> RectF?,
    shapeResolver: ((String) -> ResolvedMotionPath?)?,
): PathSample? {
    val distanceRaw = style["offset-distance"]?.trim() ?: "0px"

    // 1. ray()
    parseCssRay(rawPath)?.let { ray ->
        return sampleRay(node, ray, distanceRaw, style, viewport, fontSize, anchorX, anchorY, elementBox, coordBoxBounds)
    }

    // 2. url(#id) [<coord-box>]
    if (rawPath.startsWith("url(", ignoreCase = true)) {
        val urlPart = extractLeadingUrlToken(rawPath) ?: return null
        val resolved = shapeResolver?.invoke(urlPart)
        if (resolved != null) {
            return sampleResolvedPath(resolved.path, resolved.closedLoop, resolved.authorPathLength, distanceRaw, fontSize, viewport)
        }
        return null
    }

    // 3. Bare <coord-box> -> inset(0) on that coord-box
    val lower = rawPath.lowercase()
    if (lower in motionPathCoordBoxes) {
        val ref = coordBoxBounds(lower) ?: return null
        if (!ref.width().isFinite() || !ref.height().isFinite()) return null
        val path = Path().apply {
            addRect(ref.left, ref.top, ref.right, ref.bottom, Path.Direction.CW)
        }
        return sampleResolvedPath(path, closedLoop = true, authorPathLength = null, distanceRaw, fontSize, viewport)
    }

    // 4. <basic-shape> || <coord-box>
    val clipShape = SvgClipShape.parse(rawPath) ?: return null
    val isCssPathFunc = rawPath.startsWith("path(", ignoreCase = true) || rawPath.contains(" path(", ignoreCase = true)
    // CSS Motion Path 1 §2.1: for SVG elements whose offset-path omits an explicit <coord-box>,
    // the default reference box is view-box rather than border-box.
    val hasExplicitCoordBox = motionPathCoordBoxes.any { box ->
        val lowerPath = rawPath.lowercase()
        (lowerPath.startsWith(box) && rawPath.length > box.length && rawPath[box.length].isWhitespace()) ||
            (lowerPath.endsWith(box) && rawPath.length > box.length && rawPath[rawPath.length - box.length - 1].isWhitespace())
    }
    val outline = clipShape.outline(viewport, fontSize, style) { stroked ->
        if (!hasExplicitCoordBox && !node.isXhtml) {
            coordBoxBounds("view-box")
        } else {
            coordBoxBounds(if (stroked) "stroke-box" else "fill-box")
        }
    }
    // CSS Motion Path 1 §2.1: circle() and ellipse() start at 12 o'clock (top) proceeding clockwise,
    // and use `offset-position` as center when `at <position>` is omitted.
    val lowerTrimmed = rawPath.lowercase()
    val isCircleOrEllipse = lowerTrimmed.contains("circle(") || lowerTrimmed.contains("ellipse(")
    val finalPath = if (isCircleOrEllipse) {
        val b = outline.svgBounds()
        if (!b.isEmpty) {
            var left = b.left
            var top = b.top
            var right = b.right
            var bottom = b.bottom
            if (!lowerTrimmed.contains(" at ")) {
                val posRaw = style["offset-position"]?.trim()
                if (posRaw != null && !posRaw.equals("normal", true) && !posRaw.equals("auto", true)) {
                    val pos = cssObjectPosition(posRaw)
                    val ref = coordBoxBounds(if (!hasExplicitCoordBox && !node.isXhtml) "view-box" else "fill-box")
                    if (pos != null && ref != null) {
                        val halfW = (right - left) * 0.5f
                        val halfH = (bottom - top) * 0.5f
                        val cx = ref.left + pos.left(ref.width(), fontSize, viewport)
                        val cy = ref.top + pos.top(ref.height(), fontSize, viewport)
                        left = cx - halfW
                        right = cx + halfW
                        top = cy - halfH
                        bottom = cy + halfH
                    }
                }
            }
            Path().apply {
                arcTo(left, top, right, bottom, -90f, 180f, true)
                arcTo(left, top, right, bottom, 90f, 180f, false)
                close()
            }
        } else outline
    } else outline
    val closedShape = if (isCssPathFunc) {
        val pathStr = extractCssPathData(rawPath)
        pathStr != null && try { svgInlineTextPath(pathStr)?.singleClosedSubpath == true } catch (_: IllegalArgumentException) { false }
    } else !rawPath.contains("shape(", ignoreCase = true)
    return sampleResolvedPath(finalPath, closedLoop = closedShape, authorPathLength = null, distanceRaw, fontSize, viewport)
}

private fun extractLeadingUrlToken(source: String): String? {
    if (!source.startsWith("url(", ignoreCase = true)) return null
    val cursor = CssCursor(source.substring(4))
    cursor.until(")")
    if (cursor.take() != ')') return null
    return source.substring(0, 4 + cursor.position)
}

private fun extractCssPathData(rawPath: String): String? {
    val pathIdx = rawPath.lowercase().indexOf("path(")
    if (pathIdx < 0) return null
    val cursor = CssCursor(rawPath.substring(pathIdx + 5))
    val body = cursor.until(")")
    if (cursor.take() != ')') return null
    val inner = CssCursor(body)
    inner.skipSpace()
    if (inner.peek()?.lowercaseChar() == 'e' || inner.peek()?.lowercaseChar() == 'n') {
        val rule = inner.name()?.lowercase()
        if (rule != "nonzero" && rule != "evenodd") return null
        inner.skipSpace()
        if (inner.take() != ',') return null
        inner.skipSpace()
    }
    val quote = inner.take() ?: return null
    if (quote != '\'' && quote != '"') return null
    val data = inner.string(quote) ?: return null
    inner.skipSpace()
    return data.takeIf { inner.ended }
}

private fun sampleResolvedPath(
    path: Path,
    closedLoop: Boolean,
    authorPathLength: Double?,
    distanceRaw: String,
    fontSize: Float,
    viewport: SvgViewport,
): PathSample? {
    val total = path.measuredLength()
    val scale = if (authorPathLength != null && authorPathLength.isFinite() && authorPathLength > 0.0 && total > 0.0) {
        total / authorPathLength
    } else 1.0
    val distance = resolveOffsetDistance(distanceRaw, total.toFloat(), fontSize, viewport, scale)
    return path.sampleAtDistance(distance, closedLoop)
}

private fun resolveOffsetDistance(
    raw: String,
    totalLength: Float,
    fontSize: Float,
    viewport: SvgViewport,
    pathScale: Double = 1.0,
): Double {
    val trimmed = raw.trim()
    if (trimmed.endsWith(')')) {
        return svgLengthMath(trimmed, totalLength, fontSize, viewport, pathScale = pathScale) ?: 0.0
    }
    val resolved = svgLength(trimmed, totalLength, 0f, fontSize, viewport).toDouble()
    return if (trimmed.endsWith('%')) resolved else resolved * pathScale
}

private fun sampleRay(
    node: SvgNode,
    ray: CssRaySpec,
    distanceRaw: String,
    style: SvgStyle,
    viewport: SvgViewport,
    fontSize: Float,
    anchorX: Float,
    anchorY: Float,
    elementBox: () -> RectF?,
    coordBoxBounds: (String) -> RectF?,
): PathSample? {
    val boxKey = ray.coordBox ?: if (node.isXhtml) "border-box" else "view-box"
    val ref = coordBoxBounds(boxKey) ?: return null
    if (!ref.width().isFinite() || !ref.height().isFinite()) return null

    // Starting point of the ray: explicit `at <position>`, else `offset-position`
    val startX: Float
    val startY: Float
    val explicitPos = ray.atPosition?.let(::cssObjectPosition)
    if (explicitPos != null) {
        startX = ref.left + explicitPos.left(ref.width(), fontSize, viewport)
        startY = ref.top + explicitPos.top(ref.height(), fontSize, viewport)
    } else {
        val offsetPosRaw = style["offset-position"]?.trim()?.lowercase() ?: "normal"
        when (offsetPosRaw) {
            "normal" -> {
                startX = ref.left + ref.width() * 0.5f
                startY = ref.top + ref.height() * 0.5f
            }
            "auto" -> {
                startX = anchorX
                startY = anchorY
            }
            else -> {
                val pos = style["offset-position"]?.let(::cssObjectPosition)
                if (pos != null) {
                    startX = ref.left + pos.left(ref.width(), fontSize, viewport)
                    startY = ref.top + pos.top(ref.height(), fontSize, viewport)
                } else {
                    startX = ref.left + ref.width() * 0.5f
                    startY = ref.top + ref.height() * 0.5f
                }
            }
        }
    }

            // CSS Motion Path 1 §2.1: ray(0deg) points UP (0, -1), 90deg points RIGHT (1, 0).
    // Standard SVG tangent angle = rayAngle - 90deg.
    val tangentDeg = ray.angleDegrees - 90f
    val rad = tangentDeg.toDouble() * (PI / 180.0)
    val dirX = cos(rad)
    val dirY = sin(rad)

    val insideBox = startX >= ref.left && startX <= ref.right && startY >= ref.top && startY <= ref.bottom
    val dLeft = abs(startX - ref.left).toDouble()
    val dRight = abs(ref.right - startX).toDouble()
    val dTop = abs(startY - ref.top).toDouble()
    val dBottom = abs(ref.bottom - startY).toDouble()

    var rayLength = when (ray.size) {
        "closest-side" -> if (insideBox) minOf(dLeft, dRight, dTop, dBottom) else {
            val dx = when {
                startX < ref.left -> (ref.left - startX).toDouble()
                startX > ref.right -> (startX - ref.right).toDouble()
                else -> 0.0
            }
            val dy = when {
                startY < ref.top -> (ref.top - startY).toDouble()
                startY > ref.bottom -> (startY - ref.bottom).toDouble()
                else -> 0.0
            }
            hypot(dx, dy)
        }
        "farthest-side" -> maxOf(dLeft, dRight, dTop, dBottom)
        "closest-corner" -> hypot(minOf(dLeft, dRight), minOf(dTop, dBottom))
        "farthest-corner" -> hypot(maxOf(dLeft, dRight), maxOf(dTop, dBottom))
        "sides" -> {
            if (!insideBox) {
                0.0
            } else {
                val tx = when {
                    dirX > 1e-9 -> (ref.right - startX) / dirX
                    dirX < -1e-9 -> (ref.left - startX) / dirX
                    else -> Double.POSITIVE_INFINITY
                }
                val ty = when {
                    dirY > 1e-9 -> (ref.bottom - startY) / dirY
                    dirY < -1e-9 -> (ref.top - startY) / dirY
                    else -> Double.POSITIVE_INFINITY
                }
                minOf(tx, ty).coerceAtLeast(0.0)
            }
        }
        else -> 0.0
    }
    if (!rayLength.isFinite() || rayLength < 0.0) rayLength = 0.0

    if (ray.contain && rayLength > 0.0) {
        val eb = elementBox()
        if (eb != null && !eb.isEmpty) {
            // CSS Motion Path 1 §2.1: ray() contain reduces length by half the largest dimension of the element box.
            val halfMax = maxOf(eb.width().toDouble(), eb.height().toDouble()) * 0.5
            rayLength = (rayLength - halfMax).coerceAtLeast(0.0)
        }
    }

    // Unlike closed paths, ray() is an unbounded half-line / line: negative or >100% distances extrapolate linearly!
    val dist = resolveOffsetDistance(distanceRaw, rayLength.toFloat(), fontSize, viewport)
    val px = (startX + dist * dirX).toFloat()
    val py = (startY + dist * dirY).toFloat()
    if (!px.isFinite() || !py.isFinite()) return null
    return PathSample(px, py, tangentDeg)
}
