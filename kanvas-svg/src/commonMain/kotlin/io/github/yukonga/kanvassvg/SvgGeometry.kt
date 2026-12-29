package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Matrix
import io.github.yukonga.kanvassvg.graphics.Path
import io.github.yukonga.kanvassvg.graphics.RectF
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

internal open class SvgGeometry(
    val path: Path,
    val markers: List<SvgMarkerVertex>,
    val singleClosedSubpath: Boolean,
    val stroke: SvgStrokePath? = null,
)

// Only immutable, marker-free paths with a fixed winding rule reach this cache. Store
// the local box, never an instance's transformed or stroke-expanded reference box.
internal class SvgCachedStaticShape(parsed: SvgGeometry, val hasCollapsedSubpath: Boolean) :
    SvgGeometry(parsed.path, emptyList(), parsed.singleClosedSubpath) {
    val empty = path.isEmpty // Finalize the native path before publication.
    @Volatile private var tight: RectF? = null
    @Volatile private var hull: RectF? = null

    fun localBounds(): RectF {
        val box = tight ?: path.svgBounds().also { tight = it }
        return RectF(box)
    }

    // An enclosing control box is sufficient only for rejection. The actual fill
    // still uses the backend's winding test, and SVG 2 §8.10 uses the tight box.
    fun mayContain(x: Float, y: Float): Boolean {
        // A preceding bounds query must not change which edge samples reach the native hit test.
        val box = hull ?: RectF().also { path.computeBounds(it, false); hull = it }
        return x >= box.left && x <= box.right && y >= box.top && y <= box.bottom
    }
}

internal class SvgMarkerVertex(
    val x: Float, val y: Float, private val incoming: Float, val kind: SvgMarkerKind, private val outgoing: Float = incoming,
) {
    val angle: Float get() = if (incoming == outgoing) incoming else bisect(incoming, outgoing)

    // Non-scaling strokes live in host space. Under a skew or unequal scales the
    // bisector of the transformed tangents differs from the transformed bisector.
    fun hostAngle(transform: Matrix, vectors: FloatArray, fixed: Float?): Float {
        val first = (fixed ?: incoming) * (PI / 180.0)
        val second = (fixed ?: outgoing) * (PI / 180.0)
        vectors[0] = cos(first).toFloat()
        vectors[1] = sin(first).toFloat()
        vectors[2] = if (first == second) 0f else cos(second).toFloat()
        vectors[3] = if (first == second) 0f else sin(second).toFloat()
        transform.mapVectors(vectors)
        val start = degrees(atan2(vectors[1].toDouble(), vectors[0].toDouble()))
        if (first == second) return start
        if (abs(outgoing - incoming) == 180f) return start - 90f
        return bisect(start, degrees(atan2(vectors[3].toDouble(), vectors[2].toDouble())))
    }
}

internal enum class SvgMarkerKind { Start, Mid, End }

internal fun svgShape(
    node: SvgNode,
    viewport: SvgViewport,
    includeMarkers: Boolean = false,
    value: (String) -> String? = { node[it] },
    fillType: Path.FillType? = null,
    pathCache: SvgStaticPathCache? = null,
    smilSample: SmilEvaluatedSample = SmilEvaluatedSample.Empty,
): SvgGeometry? {
    fun stroke(closedShape: Boolean = false, smooth: Boolean = false): SvgStrokePath? {
        if (value("stroke") == "none") return null
        val join = value("stroke-linejoin")
        val cap = value("stroke-linecap")
        val customJoin = !smooth && (join == "miter-clip" || join == "arcs")
        if (customJoin) return SvgStrokePath(customJoin = true)
        if (cap != "round" && cap != "square") return null
        val dashed = value("stroke-dasharray")?.let { !it.equals("none", ignoreCase = true) } == true
        if (closedShape && !dashed) return null
        return SvgStrokePath(customJoin = false)
    }
    if (node.name == "path" || node.name == "polygon" || node.name == "polyline") {
        val attribute = if (node.name == "path") "d" else "points"
        val data = value(attribute).orEmpty()
        val hasStroke = value("stroke") != "none"
        val join = if (hasStroke) value("stroke-linejoin") else null
        val customJoin = hasStroke && (join == "miter-clip" || join == "arcs")
        val cap = if (hasStroke && !customJoin) value("stroke-linecap") else null
        val needsCapCheck = cap == "round" || cap == "square"
        val dashed = if (needsCapCheck) value("stroke-dasharray")?.let { !it.equals("none", ignoreCase = true) } == true else false
        val checkCapsOnly = !customJoin && needsCapCheck && !dashed
        // Never retain a frame's interpolated path or a caller's transient CSS override in the parsed document.
        val readOnly = pathCache != null && !includeMarkers && fillType != null
        if (readOnly && data == node[attribute] && (!hasStroke || (!customJoin && (!needsCapCheck || checkCapsOnly)))) {
            val kind: Byte = when (node.name) {
                "path" -> 0
                "polygon" -> 1
                else -> 2
            }
            val cached = pathCache.get(kind, data, fillType) ?: run {
                val builder = if (node.name == "path") {
                    parsePath(data, includeMarkers = false, stroke = null)
                } else {
                    parsePointsBuilder(data, node.name == "polygon", includeMarkers = false, stroke = null)
                }
                val parsed = builder.finish()
                parsed.path.fillType = fillType
                SvgCachedStaticShape(parsed, builder.hasCollapsedSubpath).also { pathCache.put(kind, data, fillType, it) }
            }
            if (!checkCapsOnly || !cached.hasCollapsedSubpath) return cached
            // Degenerate zero-length subpath with round/square cap: replay with full stroke outline tracking.
            return if (node.name == "path") {
                parsePath(data, includeMarkers = false, stroke = SvgStrokePath(customJoin = false)).finish()
            } else {
                parsePoints(data, node.name == "polygon", includeMarkers = false, stroke = SvgStrokePath(customJoin = false))
            }
        }
        // The cascade may replace the SMIL result, including inside a <use>.
        // Share only the sampled local path for read-only consumers using its
        // winding rule. Clips, references, markers and stroke details stay private.
        val sample = smilSample.sampleFor(node)
        val typed = sample?.attributes?.get(attribute)?.takeIf { it.text == data }?.typed
        val owner = if (readOnly && !customJoin && !needsCapCheck &&
            (typed is TypedAnimValue.SvgPathCommands || typed is TypedAnimValue.NumList)
        ) sample else null
        owner?.cachedShape?.let { if (it.path.fillType == fillType) return it }
        val details = if (customJoin || needsCapCheck) SvgStrokePath(customJoin, checkCaps = checkCapsOnly) else null
        fun parse(strokeDetails: SvgStrokePath?): SvgGeometry {
            if (node.name == "path") {
                if (typed is TypedAnimValue.SvgPathCommands) return replayPath(typed, includeMarkers, strokeDetails)
                return parsePath(data, includeMarkers, strokeDetails).finish()
            }
            val points = (typed as? TypedAnimValue.NumList)?.numbers
                ?: return parsePoints(data, node.name == "polygon", includeMarkers, strokeDetails)
            val builder = SvgPathBuilder(includeMarkers, strokeDetails)
            builder.moveTo(points[0].toFloat(), points[1].toFloat())
            for (i in 2 until points.size step 2) builder.lineTo(points[i].toFloat(), points[i + 1].toFloat())
            if (node.name == "polygon") builder.close()
            return builder.finish()
        }

        // Ordinary round and square caps stay on the native path. Retain segment data only
        // if a collapsed subpath actually needs to be painted alongside other subpaths.
        val geometry = parse(details)
        if (owner != null) {
            geometry.path.fillType = requireNotNull(fillType)
            owner.cachedShape = geometry
        }
        return if (details != null && details.requiresReplay) parse(SvgStrokePath(customJoin = false)) else geometry
    }

    if (node.name != "line" && node.name != "rect" && node.name != "circle" && node.name != "ellipse") return null
    val fontSize = svgLength(value("font-size"), 16f, 16f)
    fun length(raw: String?, relative: Float) = svgLength(raw, relative, fontSize = fontSize, viewport = viewport).finiteCoordinate()
    fun x(name: String) = length(value(name), viewport.width)
    fun y(name: String) = length(value(name), viewport.height)
    fun size(name: String, relative: Float, default: Float = 0f) =
        svgGeometrySize(value(name), relative, default, fontSize, viewport)
    fun radius(name: String, relative: Float): Float? = size(name, relative, Float.NaN).takeUnless(Float::isNaN)

    return when (node.name) {
        "line" -> SvgPathBuilder(includeMarkers, stroke(smooth = true)).apply {
            moveTo(SvgPoint(x("x1"), y("y1")))
            lineTo(SvgPoint(x("x2"), y("y2")))
        }.finish()
        "rect" -> {
            val width = size("width", viewport.width)
            val height = size("height", viewport.height)
            if (width == 0f || height == 0f) return null
            val left = x("x")
            val top = y("y")
            val right = (left + width).finiteCoordinate()
            val bottom = (top + height).finiteCoordinate()
            val rx = radius("rx", viewport.width)
            val ry = radius("ry", viewport.height)
            val radiusX = (rx ?: ry ?: 0f).coerceAtMost(width / 2f)
            val radiusY = (ry ?: rx ?: 0f).coerceAtMost(height / 2f)
            val path = Path()
            if (radiusX == 0f || radiusY == 0f) {
                path.addRect(left, top, right, bottom, Path.Direction.CW)
            } else {
                // SVG starts the contour on the top edge, which affects stroke dashes.
                path.moveTo(left + radiusX, top)
                path.lineTo(right - radiusX, top)
                path.arcTo(right - 2f * radiusX, top, right, top + 2f * radiusY, -90f, 90f, false)
                path.lineTo(right, bottom - radiusY)
                path.arcTo(right - 2f * radiusX, bottom - 2f * radiusY, right, bottom, 0f, 90f, false)
                path.lineTo(left + radiusX, bottom)
                path.arcTo(left, bottom - 2f * radiusY, left + 2f * radiusX, bottom, 90f, 90f, false)
                path.lineTo(left, top + radiusY)
                path.arcTo(left, top, left + 2f * radiusX, top + 2f * radiusY, 180f, 90f, false)
                path.close()
            }
            val outline = stroke(closedShape = true, smooth = radiusX > 0f && radiusY > 0f)
            outline?.rectangle(left, top, right, bottom, radiusX, radiusY)
            val markers = if (includeMarkers) rectangleMarkers(left, top, right, bottom, radiusX, radiusY) else emptyList()
            SvgGeometry(path, markers, singleClosedSubpath = true, stroke = outline)
        }
        "circle", "ellipse" -> {
            val cx = x("cx")
            val cy = y("cy")
            val rx: Float
            val ry: Float
            if (node.name == "circle") {
                val diagonal = (hypot(viewport.width.toDouble(), viewport.height.toDouble()) / sqrt(2.0)).toFloat()
                rx = size("r", diagonal)
                ry = rx
            } else {
                val horizontal = radius("rx", viewport.width)
                val vertical = radius("ry", viewport.height)
                rx = horizontal ?: vertical ?: 0f
                ry = vertical ?: rx
            }
            if (rx == 0f || ry == 0f) return null
            val path = Path().apply {
                addOval(
                    (cx - rx).finiteCoordinate(), (cy - ry).finiteCoordinate(),
                    (cx + rx).finiteCoordinate(), (cy + ry).finiteCoordinate(),
                    Path.Direction.CW,
                )
            }
            val outline = stroke(closedShape = true, smooth = true)
            outline?.oval(cx, cy, rx, ry)
            val markers = if (includeMarkers) listOf(
                SvgMarkerVertex(cx + rx, cy, 90f, SvgMarkerKind.Start),
                SvgMarkerVertex(cx, cy + ry, 180f, SvgMarkerKind.Mid),
                SvgMarkerVertex(cx - rx, cy, -90f, SvgMarkerKind.Mid),
                SvgMarkerVertex(cx, cy - ry, 0f, SvgMarkerKind.Mid),
                SvgMarkerVertex(cx + rx, cy, 90f, SvgMarkerKind.End),
            ) else emptyList()
            SvgGeometry(path, markers, singleClosedSubpath = true, stroke = outline)
        }
        else -> null
    }
}

private fun rectangleMarkers(
    left: Float, top: Float, right: Float, bottom: Float, rx: Float, ry: Float,
): List<SvgMarkerVertex> {
    if (rx == 0f || ry == 0f) return listOf(
        SvgMarkerVertex(left, top, -90f, SvgMarkerKind.Start, 0f),
        SvgMarkerVertex(right, top, 0f, SvgMarkerKind.Mid, 90f),
        SvgMarkerVertex(right, bottom, 90f, SvgMarkerKind.Mid, 180f),
        SvgMarkerVertex(left, bottom, 180f, SvgMarkerKind.Mid, -90f),
        SvgMarkerVertex(left, top, -90f, SvgMarkerKind.End, 0f),
    )
    return listOf(
        SvgMarkerVertex(left + rx, top, 0f, SvgMarkerKind.Start),
        SvgMarkerVertex(right - rx, top, 0f, SvgMarkerKind.Mid),
        SvgMarkerVertex(right, top + ry, 90f, SvgMarkerKind.Mid),
        SvgMarkerVertex(right, bottom - ry, 90f, SvgMarkerKind.Mid),
        SvgMarkerVertex(right - rx, bottom, 180f, SvgMarkerKind.Mid),
        SvgMarkerVertex(left + rx, bottom, 180f, SvgMarkerKind.Mid),
        SvgMarkerVertex(left, bottom - ry, -90f, SvgMarkerKind.Mid),
        SvgMarkerVertex(left, top + ry, -90f, SvgMarkerKind.Mid),
        SvgMarkerVertex(left + rx, top, 0f, SvgMarkerKind.End),
    )
}

internal fun svgNumbers(value: String?): List<Float> {
    val input = SvgNumberReader(value ?: return emptyList())
    return buildList {
        while (input.peek() != null) add(input.number())
    }
}

/** SVG 2 §8.6: the four numbers require separators, unlike path data. */
internal fun svgViewBox(value: String, strictSyntax: Boolean = false): RectF? = try {
    val input = SvgNumberReader(value)
    val left = input.number()
    val top = input.separatedNumber()
    val width = input.separatedNumber()
    val height = input.separatedNumber()
    require(input.peek() == null) { "Expected exactly four SVG viewBox numbers" }
    val right = left + width
    val bottom = top + height
    if (width < 0f || height < 0f || !right.isFinite() || !bottom.isFinite() ||
        right == left && width > 0f || bottom == top && height > 0f
    ) null else RectF(left, top, right, bottom)
} catch (error: IllegalArgumentException) {
    if (strictSyntax) throw error
    null
}

internal fun svgInlineTextPath(data: String): SvgTextPath? {
    val parsed = parsePath(data, includeMarkers = false)
    if (!parsed.hasSegments) return null
    val geometry = parsed.finish()
    return SvgTextPath(geometry.path, null, geometry.singleClosedSubpath)
}

private val transformValidationViewport = SvgViewport(1f, 1f)

internal fun validSvgTransform(value: String): Boolean {
    if (value.equals("none", true)) return true
    if (value.isBlank()) return false
    return try {
        svgTransform(value, viewport = transformValidationViewport) { 1f }
        true
    } catch (_: IllegalArgumentException) {
        false
    }
}

internal fun isSvgTransformReference(value: String?): Boolean {
    val source = value?.trimStart() ?: return false
    return source.startsWith("ref") && source.getOrNull(3)?.let { it == '(' || it.isSvgSpace() } == true
}

internal fun svgTransformReference(value: String): SvgPoint {
    val input = SvgNumberReader(value)
    require(input.name() == "ref" && input.consume('(') && input.name() == "svg") { "Invalid SVG transform reference" }
    val afterName = input.offset
    val offset = if (input.consume(')')) SvgPoint.Origin else {
        require(input.consume(',') || input.offset > afterName) { "Expected separator in SVG transform reference" }
        val x = input.number()
        val afterX = input.offset
        require(input.consume(',') || input.offset > afterX) { "Expected separator in SVG transform reference" }
        val y = input.number()
        require(input.consume(')')) { "Expected ')' after SVG transform reference" }
        SvgPoint(x, y)
    }
    require(input.peek() == null) { "SVG transform reference must stand alone" }
    return offset
}

internal fun svgTransform(
    value: String?, fontSize: Float = 16f, originZ: Float = 0f, viewport: SvgViewport? = null,
    reference: ((Boolean) -> Float)? = null,
): Matrix {
    val result = Matrix()
    val input = SvgNumberReader(value ?: return result)
    if (input.peek() == null) return result
    var name = input.name()
    if (name == "none" && input.peek() == null) return result

    val arguments = FloatArray(if (value.contains("matrix3d", true)) 16 else 6)
    var projection: SvgProjection? = null
    val matrixValues = FloatArray(9)
    var operation: Matrix? = null
    while (true) {
        require(input.consume('(')) { "Expected '(' after SVG transform $name" }
        val function = name.lowercase()
        var size = 0
        while (!input.consume(')')) {
            require(size < arguments.size) { "Too many arguments for SVG transform $name" }
            val math = if (reference != null) input.mathExpression() else null
            if (math != null) {
                arguments[size] = when {
                    function.startsWith("translate") || function == "perspective" -> {
                        val allowPercent = size < 2 && function != "translatez" && function != "perspective"
                        val vertical = function == "translatey" || size == 1
                        val extent = if (allowPercent) checkNotNull(reference)(vertical) else Float.NaN
                        if (!allowPercent && '%' in math) throw IllegalArgumentException("Invalid CSS transform percentage")
                        svgLength(math, if (allowPercent) extent else 0f, Float.NaN, fontSize, viewport).finiteCoordinate()
                    }
                    function.startsWith("rotate") && (function != "rotate3d" || size == 3) || function.startsWith("skew") ->
                        (cssAngleDegrees(math, normalize = false) ?: throw IllegalArgumentException("Invalid CSS transform angle")).toFloat().finiteCoordinate()
                    function.startsWith("scale") -> {
                        val pct = cssDimensionMath(math) { value, unit -> if (unit == "%") value / 100.0 else null }
                        (pct ?: cssNumberMath(math) ?: throw IllegalArgumentException("Invalid CSS transform scale")).toFloat().finiteCoordinate()
                    }
                    else -> (cssNumberMath(math) ?: throw IllegalArgumentException("Invalid CSS transform number")).toFloat().finiteCoordinate()
                }
            } else {
                val number = input.number(allowUnit = reference != null)
                val unit = if (reference != null) input.unit() else ""
                arguments[size] = when {
                    unit.isEmpty() -> number
                    function.startsWith("scale") && unit == "%" -> (number / 100f).finiteCoordinate()
                    function.startsWith("translate") || function == "perspective" -> {
                        require(unit != "%" || size < 2 && function != "translatez" && function != "perspective")
                        val vertical = function == "translatey" || size == 1
                        val extent = if (unit == "%") checkNotNull(reference)(vertical) else 0f
                        svgLength("$number$unit", extent, Float.NaN, fontSize, viewport).finiteCoordinate()
                    }
                    function.startsWith("rotate") && (function != "rotate3d" || size == 3) || function.startsWith("skew") -> when (unit) {
                        "deg" -> number
                        "rad" -> (number * 180.0 / PI).toFloat()
                        "grad" -> number * 0.9f
                        "turn" -> number * 360f
                        else -> throw IllegalArgumentException("Invalid CSS transform angle")
                    }
                    else -> throw IllegalArgumentException("Invalid CSS transform unit")
                }
            }
            size++
        }

        // SVG presents transforms in coordinate-system order. Matrix pre-operations
        // right-multiply the current matrix, so the list is accumulated left to right.
        when (function) {
            "matrix" -> {
                require(size == 6) { "SVG matrix requires six arguments" }
                matrixValues[0] = arguments[0]
                matrixValues[1] = arguments[2]
                matrixValues[2] = arguments[4]
                matrixValues[3] = arguments[1]
                matrixValues[4] = arguments[3]
                matrixValues[5] = arguments[5]
                matrixValues[8] = 1f
                val next = operation ?: Matrix().also { operation = it }
                next.setValues(matrixValues)
                result.preConcat(next)
            }
            "translate" -> {
                require(size in 1..2) { "SVG translate requires one or two arguments" }
                result.preTranslate(arguments[0], if (size == 2) arguments[1] else 0f)
            }
            "translatex", "translatey" -> {
                require(size == 1)
                if (name.equals("translateX", true)) result.preTranslate(arguments[0], 0f)
                else result.preTranslate(0f, arguments[0])
            }
            "scale" -> {
                require(size in 1..2) { "SVG scale requires one or two arguments" }
                result.preScale(arguments[0], if (size == 2) arguments[1] else arguments[0])
            }
            "scalex", "scaley" -> {
                require(size == 1)
                if (name.equals("scaleX", true)) result.preScale(arguments[0], 1f)
                else result.preScale(1f, arguments[0])
            }
            "rotate" -> when (size) {
                1 -> result.preRotate(arguments[0] % 360f)
                3 -> result.preRotate(arguments[0] % 360f, arguments[1], arguments[2])
                else -> throw IllegalArgumentException("SVG rotate requires one or three arguments")
            }
            "skew", "skewx", "skewy" -> {
                val both = name.equals("skew", true)
                require(size == 1 || both && size == 2) { "Invalid CSS skew arguments" }
                val first = tan((arguments[0] % 180f) * (PI / 180.0)).toFloat()
                val second = if (size == 2) tan((arguments[1] % 180f) * (PI / 180.0)).toFloat() else 0f
                if (name.equals("skewY", true)) result.preSkew(0f, first) else result.preSkew(first, second)
            }
            else -> {
                val transform = projection ?: SvgProjection().also { projection = it }
                transform.appendPlane(result, matrixValues)
                transform.append(function, arguments, size)
            }
        }
        if (input.peek() == null) break
        input.consume(',')
        name = input.name()
    }
    if (projection == null) result.getValues(matrixValues) else projection.project(result, matrixValues, originZ)
    require(matrixValues.all(Float::isFinite)) { "SVG transform exceeds the coordinate range" }
    return result
}

private fun parsePoints(value: String, closed: Boolean, includeMarkers: Boolean, stroke: SvgStrokePath?): SvgGeometry =
    parsePointsBuilder(value, closed, includeMarkers, stroke).finish()

// SVG 2 §10.6: unlike path arguments, points require whitespace or a single comma.
// Emit complete pairs only. Geometry keeps the prefix on error; animation must not
// turn a malformed list into a valid interpolation endpoint.
private inline fun readPointPairs(value: String, emit: (Float, Float) -> Unit): Boolean {
    val input = SvgNumberReader(value)
    if (input.peek() == null) return false
    try {
        var x = input.number(pointCoordinate = true)
        while (true) {
            val y = input.separatedNumber(pointCoordinate = true)
            emit(x, y)
            val end = input.offset
            if (input.peek() == null) return true
            if (input.offset == end && value[end] != ',') return false
            x = input.number(pointCoordinate = true)
        }
    } catch (_: SvgNumberSyntaxException) {
        return false
    }
}

internal fun parseAnimatedPointCoordinates(value: String): DoubleArray? {
    var coordinates = DoubleArray(8)
    var count = 0
    val valid = readPointPairs(value) { x, y ->
        if (count == 2048) return null
        if (count == coordinates.size) coordinates = coordinates.copyOf(count * 2)
        coordinates[count++] = x.toDouble()
        coordinates[count++] = y.toDouble()
    }
    if (!valid) return null
    return if (count == coordinates.size) coordinates else coordinates.copyOf(count)
}

private fun parsePointsBuilder(value: String, closed: Boolean, includeMarkers: Boolean, stroke: SvgStrokePath?): SvgPathBuilder {
    val builder = SvgPathBuilder(includeMarkers, stroke)
    var hasPoint = false
    readPointPairs(value) { x, y ->
        if (hasPoint) builder.lineTo(x, y) else {
            builder.moveTo(x, y)
            hasPoint = true
        }
    }
    if (closed && hasPoint) builder.close()
    return builder
}

// Normalized SMIL commands still go through the ordinary path builder for tangents, markers and caps.
private fun replayPath(commands: TypedAnimValue.SvgPathCommands, includeMarkers: Boolean, stroke: SvgStrokePath?): SvgGeometry {
    val builder = SvgPathBuilder(includeMarkers, stroke)
    var previous = ' '
    var controlX = 0f
    var controlY = 0f
    commands.forEachCommand { command, v, start ->
        val end = start + command.args.size
        when (command.verb) {
            'M' -> builder.moveTo(v[start].toFloat(), v[start + 1].toFloat())
            'L' -> builder.lineTo(v[start].toFloat(), v[start + 1].toFloat())
            'H' -> builder.lineTo(v[start].toFloat(), builder.curY)
            'V' -> builder.lineTo(builder.curX, v[start].toFloat())
            'Q', 'T' -> {
                val smooth = command.verb == 'T'
                val reflect = previous == 'Q' || previous == 'T'
                controlX = if (smooth) reflectedControl(builder.curX, controlX, reflect) else v[start].toFloat()
                controlY = if (smooth) reflectedControl(builder.curY, controlY, reflect) else v[start + 1].toFloat()
                builder.quadTo(controlX, controlY, v[end - 2].toFloat(), v[end - 1].toFloat())
            }
            'C', 'S' -> {
                val smooth = command.verb == 'S'
                val reflect = previous == 'C' || previous == 'S'
                val x1 = if (smooth) reflectedControl(builder.curX, controlX, reflect) else v[start].toFloat()
                val y1 = if (smooth) reflectedControl(builder.curY, controlY, reflect) else v[start + 1].toFloat()
                controlX = v[end - 4].toFloat()
                controlY = v[end - 3].toFloat()
                builder.cubicTo(x1, y1, controlX, controlY, v[end - 2].toFloat(), v[end - 1].toFloat())
            }
            'A' -> builder.arcTo(v[start].toFloat(), v[start + 1].toFloat(), v[start + 2].toFloat(),
                v[start + 3] != 0.0, v[start + 4] != 0.0, v[start + 5].toFloat(), v[start + 6].toFloat())
            'Z' -> builder.close()
        }
        previous = command.verb
    }
    return builder.finish()
}

private fun reflectedControl(current: Float, control: Float, reflect: Boolean) =
    if (reflect) current + (current - control) else current

private fun parsePath(value: String, includeMarkers: Boolean, stroke: SvgStrokePath? = null): SvgPathBuilder {
    val input = SvgNumberReader(value)
    val builder = SvgPathBuilder(includeMarkers, stroke, trackTangent = 'b' in value)
    val first = input.peek()
    if (first != 'M' && first != 'm') return builder
    var command = '\u0000'
    var previous = '\u0000'
    var controlX = 0f
    var controlY = 0f
    var bearing = 0f
    var cosBearing = 1f
    var sinBearing = 0f
    try {
        while (true) {
            val next = input.peek() ?: break
            if (next in 'A'..'Z' || next in 'a'..'z') {
                command = next
                input.consume(next)
            }
            val relative = command in 'a'..'z'
            val operation = command.uppercaseChar()
            when (operation) {
                'B' -> {
                    val angle = input.number() % 360f
                    bearing = if (relative) ((if (previous == 'B') bearing else builder.tangent) + angle) % 360f else angle
                    val radians = bearing * PI / 180.0
                    cosBearing = cos(radians).toFloat()
                    sinBearing = sin(radians).toFloat()
                }
                'M' -> {
                    val rx = input.number()
                    val ry = input.number()
                    val x: Float
                    val y: Float
                    if (!relative) { x = rx; y = ry }
                    else if (bearing == 0f) { x = builder.curX + rx; y = builder.curY + ry }
                    else { x = builder.curX + rx * cosBearing - ry * sinBearing; y = builder.curY + rx * sinBearing + ry * cosBearing }
                    builder.moveTo(x, y)
                    command = if (relative) 'l' else 'L'
                }
                'L' -> {
                    val rx = input.number()
                    val ry = input.number()
                    val x: Float
                    val y: Float
                    if (!relative) { x = rx; y = ry }
                    else if (bearing == 0f) { x = builder.curX + rx; y = builder.curY + ry }
                    else { x = builder.curX + rx * cosBearing - ry * sinBearing; y = builder.curY + rx * sinBearing + ry * cosBearing }
                    builder.lineTo(x, y)
                }
                'H' -> {
                    val v = input.number()
                    if (relative) {
                        if (bearing == 0f) builder.lineTo(builder.curX + v, builder.curY)
                        else builder.lineTo(builder.curX + v * cosBearing, builder.curY + v * sinBearing)
                    } else builder.lineTo(v, builder.curY)
                }
                'V' -> {
                    val v = input.number()
                    if (relative) {
                        if (bearing == 0f) builder.lineTo(builder.curX, builder.curY + v)
                        else builder.lineTo(builder.curX - v * sinBearing, builder.curY + v * cosBearing)
                    } else builder.lineTo(builder.curX, v)
                }
                'C', 'S' -> {
                    val cx1: Float
                    val cy1: Float
                    if (operation == 'C') {
                        val rx = input.number()
                        val ry = input.number()
                        if (!relative) { cx1 = rx; cy1 = ry }
                        else if (bearing == 0f) { cx1 = builder.curX + rx; cy1 = builder.curY + ry }
                        else { cx1 = builder.curX + rx * cosBearing - ry * sinBearing; cy1 = builder.curY + rx * sinBearing + ry * cosBearing }
                    } else {
                        val reflect = previous == 'C' || previous == 'S'
                        cx1 = reflectedControl(builder.curX, controlX, reflect)
                        cy1 = reflectedControl(builder.curY, controlY, reflect)
                    }
                    val r2x = input.number()
                    val r2y = input.number()
                    val cx2: Float
                    val cy2: Float
                    if (!relative) { cx2 = r2x; cy2 = r2y }
                    else if (bearing == 0f) { cx2 = builder.curX + r2x; cy2 = builder.curY + r2y }
                    else { cx2 = builder.curX + r2x * cosBearing - r2y * sinBearing; cy2 = builder.curY + r2x * sinBearing + r2y * cosBearing }
                    val rex = input.number()
                    val rey = input.number()
                    val ex: Float
                    val ey: Float
                    if (!relative) { ex = rex; ey = rey }
                    else if (bearing == 0f) { ex = builder.curX + rex; ey = builder.curY + rey }
                    else { ex = builder.curX + rex * cosBearing - rey * sinBearing; ey = builder.curY + rex * sinBearing + rey * cosBearing }
                    builder.cubicTo(cx1, cy1, cx2, cy2, ex, ey)
                    controlX = cx2
                    controlY = cy2
                }
                'Q', 'T' -> {
                    val qx: Float
                    val qy: Float
                    if (operation == 'Q') {
                        val rx = input.number()
                        val ry = input.number()
                        if (!relative) { qx = rx; qy = ry }
                        else if (bearing == 0f) { qx = builder.curX + rx; qy = builder.curY + ry }
                        else { qx = builder.curX + rx * cosBearing - ry * sinBearing; qy = builder.curY + rx * sinBearing + ry * cosBearing }
                    } else {
                        val reflect = previous == 'Q' || previous == 'T'
                        qx = reflectedControl(builder.curX, controlX, reflect)
                        qy = reflectedControl(builder.curY, controlY, reflect)
                    }
                    val rex = input.number()
                    val rey = input.number()
                    val ex: Float
                    val ey: Float
                    if (!relative) { ex = rex; ey = rey }
                    else if (bearing == 0f) { ex = builder.curX + rex; ey = builder.curY + rey }
                    else { ex = builder.curX + rex * cosBearing - rey * sinBearing; ey = builder.curY + rex * sinBearing + rey * cosBearing }
                    builder.quadTo(qx, qy, ex, ey)
                    controlX = qx
                    controlY = qy
                }
                'A' -> {
                    val rx = input.number()
                    val ry = input.number()
                    val rotation = input.number() + if (relative) bearing else 0f
                    val largeArc = input.flag()
                    val sweep = input.flag()
                    val rex = input.number()
                    val rey = input.number()
                    val ex: Float
                    val ey: Float
                    if (!relative) { ex = rex; ey = rey }
                    else if (bearing == 0f) { ex = builder.curX + rex; ey = builder.curY + rey }
                    else { ex = builder.curX + rex * cosBearing - rey * sinBearing; ey = builder.curY + rex * sinBearing + rey * cosBearing }
                    builder.arcTo(rx, ry, rotation, largeArc, sweep, ex, ey)
                }
                'Z' -> {
                    builder.close()
                    command = '\u0000'
                }
                else -> break
            }
            if (operation != 'M' && operation != 'B') builder.hasSegments = true
            previous = operation
        }
    } catch (_: SvgNumberSyntaxException) {
        // Each segment is appended only after all its arguments have been read.
    }
    return builder
}

private class SvgNumberSyntaxException(message: String) : IllegalArgumentException(message)

private class SvgNumberReader(private val source: String) {
    var offset = 0
        private set
    private var afterValue = false

    fun peek(): Char? {
        while (offset < source.length && source[offset].isSvgSpace()) offset++
        return source.getOrNull(offset)
    }

    fun consume(char: Char): Boolean {
        if (peek() != char) return false
        offset++
        afterValue = false
        return true
    }

    fun name(): String {
        peek()
        val start = offset
        while (offset < source.length && (source[offset] in 'a'..'z' || source[offset] in 'A'..'Z' || source[offset] in '0'..'9')) {
            offset++
        }
        require(offset > start) { "Expected SVG transform name at offset $offset" }
        return source.substring(start, offset)
    }

    fun point(origin: SvgPoint = SvgPoint.Origin) = SvgPoint(number() + origin.x, number() + origin.y)

    fun number(allowUnit: Boolean = false, pointCoordinate: Boolean = false): Float {
        prepareValue()
        val start = offset
        skipSign()
        val hasInteger = skipDigits()
        val hasFraction = if (source.getOrNull(offset) == '.') {
            offset++
            val digits = skipDigits()
            if (pointCoordinate && !digits) throw SvgNumberSyntaxException("Expected fractional digits at offset $offset")
            digits
        } else {
            false
        }
        if (!hasInteger && !hasFraction) throw SvgNumberSyntaxException("Expected SVG number at offset $start")
        val exponent = source.getOrNull(offset)
        if ((exponent == 'e' || exponent == 'E') &&
            (!allowUnit || source.getOrNull(offset + 1)?.let { it in '0'..'9' || it == '+' || it == '-' } == true)
        ) {
            offset++
            skipSign()
            if (!skipDigits()) throw SvgNumberSyntaxException("Expected SVG exponent at offset $offset")
        }
        val result = parseFastFloat(source, start, offset)
        if (pointCoordinate && !result.isFinite()) throw SvgNumberSyntaxException("Invalid point coordinate at offset $start")
        return result.finiteCoordinate()
    }

    fun separatedNumber(pointCoordinate: Boolean = false): Float {
        val start = offset
        if (!consume(',') && offset == start) throw SvgNumberSyntaxException("Expected separator at offset $offset")
        return number(pointCoordinate = pointCoordinate)
    }

    fun mathExpression(): String? {
        val savedOffset = offset
        val savedAfter = afterValue
        prepareValue()
        val start = offset
        var nameEnd = start
        while (nameEnd < source.length && (source[nameEnd].lowercaseChar() in 'a'..'z' || source[nameEnd] in '0'..'9')) nameEnd++
        if (nameEnd == start || source.getOrNull(nameEnd) != '(') {
            offset = savedOffset
            afterValue = savedAfter
            return null
        }
        var depth = 0
        var index = nameEnd
        while (index < source.length) {
            when (source[index]) {
                '(' -> depth++
                ')' -> if (--depth == 0) {
                    offset = index + 1
                    return source.substring(start, offset)
                }
            }
            index++
        }
        throw SvgNumberSyntaxException("Unterminated CSS math expression in transform")
    }

    fun unit(): String {
        val start = offset
        if (source.getOrNull(offset) == '%') offset++
        else while (source.getOrNull(offset)?.let { it.lowercaseChar() in 'a'..'z' } == true) offset++
        return source.substring(start, offset).lowercase()
    }

    fun flag(): Boolean {
        prepareValue()
        val digit = source.getOrNull(offset)
        if (digit != '0' && digit != '1') throw SvgNumberSyntaxException("Expected SVG arc flag at offset $offset")
        offset++
        return digit == '1'
    }

    private fun prepareValue() {
        if (afterValue) consume(',')
        peek()
        afterValue = true
    }

    private fun skipSign() {
        val sign = source.getOrNull(offset)
        if (sign == '+' || sign == '-') offset++
    }

    private fun skipDigits(): Boolean {
        val start = offset
        while (offset < source.length && source[offset] in '0'..'9') offset++
        return offset > start
    }
}

private fun Char.isSvgSpace() = this == ' ' || this == '\t' || this == '\r' || this == '\n' || this == '\u000c'

private fun Float.finiteCoordinate(): Float {
    require(isFinite()) { "SVG coordinate is outside the finite float range" }
    return this
}

internal data class SvgPoint(val x: Float, val y: Float) {
    init {
        x.finiteCoordinate()
        y.finiteCoordinate()
    }

    fun reflect(point: SvgPoint) = SvgPoint(x + (x - point.x), y + (y - point.y))

    fun directionTo(end: SvgPoint): Float {
        if (x == end.x && y == end.y) return Float.NaN
        return degrees(atan2(end.y.toDouble() - y, end.x.toDouble() - x))
    }

    companion object {
        val Origin = SvgPoint(0f, 0f)
    }
}

private class SvgPathBuilder(includeMarkers: Boolean, private val stroke: SvgStrokePath?, private val trackTangent: Boolean = false) {
    var tangent = 0f
        private set

    private fun recordDirection(sx: Float, sy: Float, ex: Float, ey: Float) {
        if (trackTangent && (sx != ex || sy != ey)) {
            tangent = degrees(atan2(ey.toDouble() - sy, ex.toDouble() - sx))
        }
    }
    private val path = Path()
    private val markers = if (includeMarkers) SvgPathMarkers() else null
    private var hasStart = false
    private var startX = 0f
    private var startY = 0f
    private var closed = false
    private var subpaths = 0
    private var contourHasSeg = false
    private var contourCollapsed = false
    private var foundCollapsed = false
    val hasCollapsedSubpath: Boolean get() = foundCollapsed || contourCollapsed
    var hasSegments = false
    var curX = 0f
        private set
    var curY = 0f
        private set

    private fun trackCollapsedMove() {
        foundCollapsed = foundCollapsed || contourCollapsed
        contourHasSeg = false
        contourCollapsed = false
    }

    private fun trackCollapsedSegment(zero: Boolean, close: Boolean = false) {
        contourCollapsed = zero && (!contourHasSeg || contourCollapsed)
        contourHasSeg = true
        if (close) trackCollapsedMove()
    }

    fun moveTo(point: SvgPoint) = moveTo(point.x, point.y)

    fun moveTo(x: Float, y: Float) {
        x.finiteCoordinate()
        y.finiteCoordinate()
        if (hasStart) markers?.finishSubpath(SvgPoint(startX, startY), closed)
        closed = false
        subpaths++
        hasStart = true
        startX = x
        startY = y
        tangent = 0f
        curX = x
        curY = y
        path.moveTo(x, y)
        trackCollapsedMove()
        stroke?.move()
    }

    fun lineTo(point: SvgPoint) = lineTo(point.x, point.y)

    fun lineTo(x: Float, y: Float) {
        x.finiteCoordinate()
        y.finiteCoordinate()
        beginAfterClose()
        path.lineTo(x, y)
        trackCollapsedSegment(curX == x && curY == y)
        if (stroke != null || markers != null) {
            val s = SvgPoint(curX, curY)
            val e = SvgPoint(x, y)
            stroke?.segment(s, e)
            markers?.line(s, e)
        }
        recordDirection(curX, curY, x, y)
        curX = x
        curY = y
    }

    fun quadTo(cx: Float, cy: Float, x: Float, y: Float) {
        cx.finiteCoordinate(); cy.finiteCoordinate(); x.finiteCoordinate(); y.finiteCoordinate()
        beginAfterClose()
        path.quadTo(cx, cy, x, y)
        trackCollapsedSegment(curX == x && curY == y && curX == cx && curY == cy)
        if (stroke != null || markers != null) {
            val s = SvgPoint(curX, curY)
            val c = SvgPoint(cx, cy)
            val e = SvgPoint(x, y)
            stroke?.segment(s, e, c)
            markers?.add(
                e,
                s.directionTo(c).orDirection { s.directionTo(e) },
                c.directionTo(e).orDirection { s.directionTo(e) },
            )
        }
        if (trackTangent) {
            if (cx == x && cy == y) recordDirection(curX, curY, x, y)
            else recordDirection(cx, cy, x, y)
        }
        curX = x
        curY = y
    }

    fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float) {
        x1.finiteCoordinate(); y1.finiteCoordinate(); x2.finiteCoordinate(); y2.finiteCoordinate()
        x.finiteCoordinate(); y.finiteCoordinate()
        beginAfterClose()
        path.cubicTo(x1, y1, x2, y2, x, y)
        trackCollapsedSegment(curX == x && curY == y && curX == x1 && curY == y1 && curX == x2 && curY == y2)
        if (stroke != null || markers != null) {
            val s = SvgPoint(curX, curY)
            val c1 = SvgPoint(x1, y1)
            val c2 = SvgPoint(x2, y2)
            val e = SvgPoint(x, y)
            stroke?.segment(s, e, c1, c2)
            markers?.add(
                e,
                s.directionTo(c1).orDirection { s.directionTo(c2) }.orDirection { s.directionTo(e) },
                c2.directionTo(e).orDirection { c1.directionTo(e) }.orDirection { s.directionTo(e) },
            )
        }
        if (trackTangent) {
            when {
                x2 != x || y2 != y -> recordDirection(x2, y2, x, y)
                x1 != x || y1 != y -> recordDirection(x1, y1, x, y)
                else -> recordDirection(curX, curY, x, y)
            }
        }
        curX = x
        curY = y
    }

    fun arcTo(rx: Float, ry: Float, rotation: Float, largeArc: Boolean, sweep: Boolean, ex: Float, ey: Float) {
        ex.finiteCoordinate(); ey.finiteCoordinate()
        if (curX == ex && curY == ey) return
        if (rx == 0f || ry == 0f) {
            lineTo(ex, ey)
            return
        }
        beginAfterClose()
        val s = SvgPoint(curX, curY)
        val e = SvgPoint(ex, ey)
        val arc = SvgArc(s, e, abs(rx.toDouble()), abs(ry.toDouble()), rotation, largeArc, sweep)
        arc.appendTo(path, s, e)
        trackCollapsedSegment(false)
        stroke?.segment(s, e, arc = arc)
        markers?.add(e, arc.startDirection, arc.endDirection)
        if (trackTangent) tangent = arc.endDirection
        curX = ex
        curY = ey
    }

    fun close() {
        beginAfterClose()
        require(hasStart)
        if (stroke != null && curX == startX && curY == startY && !stroke.hasContour) path.lineTo(startX, startY)
        path.close()
        trackCollapsedSegment(curX == startX && curY == startY, close = true)
        if (stroke != null || markers != null) {
            val s = SvgPoint(curX, curY)
            val e = SvgPoint(startX, startY)
            stroke?.segment(s, e, close = true)
            markers?.line(s, e)
        }
        recordDirection(curX, curY, startX, startY)
        curX = startX
        curY = startY
        closed = true
    }

    fun finish(): SvgGeometry {
        if (hasStart) markers?.finishSubpath(SvgPoint(startX, startY), closed)
        return SvgGeometry(path, markers?.finish() ?: emptyList(), closed && subpaths == 1, stroke)
    }

    private fun beginAfterClose() {
        if (!closed) return
        markers?.continueAfterClose(SvgPoint(curX, curY))
        closed = false
        subpaths++
        path.moveTo(curX, curY)
    }
}

private class SvgPathMarkers {
    private class Segment(val end: SvgPoint, var outgoing: Float, var incoming: Float)
    private class Subpath(val first: SvgPoint, val end: Int, val closed: Boolean, val implicit: Boolean)

    private val segments = ArrayList<Segment>()
    private val subpaths = ArrayList<Subpath>()
    private var implicit = false

    fun line(start: SvgPoint, end: SvgPoint) {
        val angle = start.directionTo(end)
        add(end, angle, angle)
    }

    fun add(end: SvgPoint, outgoing: Float, incoming: Float) {
        segments.add(Segment(end, outgoing, incoming))
    }

    fun continueAfterClose(first: SvgPoint) {
        finishSubpath(first, closed = true)
        implicit = true
    }

    fun finishSubpath(first: SvgPoint, closed: Boolean) {
        subpaths.add(Subpath(first, segments.size, closed, implicit))
        implicit = false
    }

    // SVG 2 path directionality searches the whole path for non-zero segments.
    // A run borrows its start and end tangents independently, even across a move.
    private fun resolveDirections() {
        var previous = Float.NaN
        var index = 0
        while (index < segments.size) {
            val segment = segments[index]
            if (!segment.outgoing.isNaN()) {
                previous = segment.incoming
                index++
                continue
            }
            val start = index
            while (index < segments.size && segments[index].outgoing.isNaN()) index++
            val next = segments.getOrNull(index)?.outgoing ?: previous.orDirection { 0f }
            val outgoing = previous.orDirection { next }
            for (zero in start until index) {
                segments[zero].outgoing = outgoing
                segments[zero].incoming = next
            }
        }
    }

    fun finish(): List<SvgMarkerVertex> {
        if (subpaths.isEmpty()) return emptyList()
        resolveDirections()
        val markers = ArrayList<SvgMarkerVertex>(segments.size + subpaths.size)
        var start = 0
        for (index in subpaths.indices) {
            val subpath = subpaths[index]
            val last = index == subpaths.lastIndex
            val firstKind = if (index == 0) SvgMarkerKind.Start else SvgMarkerKind.Mid
            val lastKind = if (last) SvgMarkerKind.End else SvgMarkerKind.Mid
            if (start == subpath.end) {
                val point = subpath.first
                if (!last || index == 0) markers.add(SvgMarkerVertex(point.x, point.y, 0f, firstKind))
                if (last) markers.add(SvgMarkerVertex(point.x, point.y, 0f, lastKind))
                continue
            }
            val outgoing = segments[start].outgoing
            val incoming = segments[subpath.end - 1].incoming
            val before = when {
                subpath.implicit -> segments[start - 1].incoming
                subpath.closed -> incoming
                else -> outgoing
            }
            markers.add(SvgMarkerVertex(subpath.first.x, subpath.first.y, before, firstKind, outgoing))
            for (i in start until subpath.end - 1) {
                val segment = segments[i]
                markers.add(SvgMarkerVertex(segment.end.x, segment.end.y, segment.incoming, SvgMarkerKind.Mid, segments[i + 1].outgoing))
            }
            // A drawing command after Z shares the close vertex with the next subpath.
            if (last || !subpaths[index + 1].implicit) {
                val end = segments[subpath.end - 1].end
                markers.add(SvgMarkerVertex(end.x, end.y, incoming, lastKind, if (subpath.closed) outgoing else incoming))
            }
            start = subpath.end
        }
        return markers
    }
}

private inline fun Float.orDirection(fallback: () -> Float) = if (isNaN()) fallback() else this

private fun bisect(incoming: Float, outgoing: Float): Float {
    var difference = outgoing - incoming
    if (difference >= 180f) difference -= 360f
    if (difference < -180f) difference += 360f
    val angle = incoming + difference / 2f
    return when {
        angle > 180f -> angle - 360f
        angle < -180f -> angle + 360f
        else -> angle
    }
}

private fun degrees(radians: Double) = (radians * (180.0 / PI)).toFloat()

internal class SvgArc(
    start: SvgPoint,
    end: SvgPoint,
    rx: Double,
    ry: Double,
    rotation: Float,
    largeArc: Boolean,
    sweep: Boolean,
) {
    private val axisXX: Double
    private val axisXY: Double
    private val axisYX: Double
    private val axisYY: Double
    private val startCos: Double
    private val startSin: Double
    private val endCos: Double
    private val endSin: Double
    private val sweepAngle: Double
    private val sign = if (sweep) 1.0 else -1.0

    init {
        // SVG 1.1 F.6.5–6.6: work in the ellipse's normalized coordinate system.
        val phi = (rotation % 360f) * (PI / 180.0)
        val cosPhi = cos(phi)
        val sinPhi = sin(phi)
        val dx = (start.x.toDouble() - end.x) / 2.0
        val dy = (start.y.toDouble() - end.y) / 2.0
        val normalizedX = (cosPhi * dx + sinPhi * dy) / rx
        val normalizedY = (-sinPhi * dx + cosPhi * dy) / ry
        val distance = hypot(normalizedX, normalizedY)
        val scale = distance.coerceAtLeast(1.0)
        val halfChord = distance.coerceAtMost(1.0)
        val centerSign = if (largeArc == sweep) -1.0 else 1.0
        val centerOffset = centerSign * sqrt(1.0 - halfChord * halfChord)
        val centerX = centerOffset * (normalizedY / distance)
        val centerY = -centerOffset * (normalizedX / distance)
        startCos = normalizedX / scale - centerX
        startSin = normalizedY / scale - centerY
        endCos = -normalizedX / scale - centerX
        endSin = -normalizedY / scale - centerY
        axisXX = rx * scale * cosPhi
        axisXY = rx * scale * sinPhi
        axisYX = -ry * scale * sinPhi
        axisYY = ry * scale * cosPhi
        val minorAngle = 2.0 * asin(halfChord)
        sweepAngle = sign * (if (largeArc) 2.0 * PI - minorAngle else minorAngle)
    }

    fun strokeSample(start: SvgPoint, end: SvgPoint, t: Double): StrokeSample {
        val angle = t * sweepAngle
        val c = startCos * cos(angle) - startSin * sin(angle)
        val s = startSin * cos(angle) + startCos * sin(angle)
        val point = when (t) {
            0.0 -> StrokeVector(start)
            1.0 -> StrokeVector(end)
            else -> StrokeVector(
                start.x + axisXX * (c - startCos) + axisYX * (s - startSin),
                start.y + axisXY * (c - startCos) + axisYY * (s - startSin),
            )
        }
        return StrokeSample(
            point, StrokeVector(sign * tangentX(c, s), sign * tangentY(c, s)),
            StrokeVector(-axisXX * c - axisYX * s, -axisXY * c - axisYY * s),
        )
    }

    val startDirection: Float get() = tangentAngle(startCos, startSin)
    val endDirection: Float get() = tangentAngle(endCos, endSin)

    fun appendTo(path: Path, start: SvgPoint, end: SvgPoint) {
        if (axisXY == 0.0 && axisYX == 0.0) {
            val cx = start.x - axisXX * startCos
            val cy = start.y - axisYY * startSin
            path.arcTo(
                (cx - axisXX).toFloat().finiteCoordinate(), (cy - axisYY).toFloat().finiteCoordinate(),
                (cx + axisXX).toFloat().finiteCoordinate(), (cy + axisYY).toFloat().finiteCoordinate(),
                degrees(atan2(startSin, startCos)), degrees(sweepAngle), false,
            )
            return
        }
        // A cubic per quarter turn also handles rotated ellipses on all supported API levels.
        val count = ceil(abs(sweepAngle) / (PI / 2.0)).toInt().coerceAtLeast(1)
        val step = sweepAngle / count
        val controlScale = 4.0 / 3.0 * tan(step / 4.0)
        var x = start.x.toDouble()
        var y = start.y.toDouble()
        var cosine = startCos
        var sine = startSin
        val angle = atan2(startSin, startCos)
        for (index in 1..count) {
            val last = index == count
            val nextAngle = angle + step * index
            val nextCosine = if (last) endCos else cos(nextAngle)
            val nextSine = if (last) endSin else sin(nextAngle)
            val deltaCosine = nextCosine - startCos
            val deltaSine = nextSine - startSin
            val nextX = if (last) end.x.toDouble() else start.x + axisXX * deltaCosine + axisYX * deltaSine
            val nextY = if (last) end.y.toDouble() else start.y + axisXY * deltaCosine + axisYY * deltaSine
            path.cubicTo(
                (x + controlScale * tangentX(cosine, sine)).toFloat().finiteCoordinate(),
                (y + controlScale * tangentY(cosine, sine)).toFloat().finiteCoordinate(),
                (nextX - controlScale * tangentX(nextCosine, nextSine)).toFloat().finiteCoordinate(),
                (nextY - controlScale * tangentY(nextCosine, nextSine)).toFloat().finiteCoordinate(),
                nextX.toFloat().finiteCoordinate(),
                nextY.toFloat().finiteCoordinate(),
            )
            x = nextX
            y = nextY
            cosine = nextCosine
            sine = nextSine
        }
    }

    private fun tangentX(cosine: Double, sine: Double) = -axisXX * sine + axisYX * cosine
    private fun tangentY(cosine: Double, sine: Double) = -axisXY * sine + axisYY * cosine

    private fun tangentAngle(cosine: Double, sine: Double) =
        degrees(atan2(sign * tangentY(cosine, sine), sign * tangentX(cosine, sine)))
}
