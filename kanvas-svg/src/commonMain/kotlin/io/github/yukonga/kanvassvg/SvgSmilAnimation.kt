package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Color
import io.github.yukonga.kanvassvg.graphics.Matrix
import io.github.yukonga.kanvassvg.graphics.Path
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal val smilAnimationElements = setOf(
    "animate",
    "animateTransform",
    "animateMotion",
    "animateColor",
    "set",
    "mpath",
)

internal val smilActiveAnimationElements = setOf(
    "animate",
    "animateTransform",
    "animateMotion",
    "animateColor",
    "set",
)

// Strict allowlist of SVG attributes permitted as SMIL `attributeName` targets in `SvgInput.Readme`.
private val readmeAllowedAnimatedAttributes = setOf(
    // Geometry & viewport
    "x", "y", "width", "height", "cx", "cy", "r", "rx", "ry",
    "x1", "y1", "x2", "y2", "d", "points", "viewbox", "preserveaspectratio", "pathlength",
    // Transform
    "transform", "gradienttransform", "patterntransform",
    // Paint, stroke, opacity & visibility
    "fill", "fill-opacity", "fill-rule",
    "stroke", "stroke-opacity", "stroke-width", "stroke-linecap", "stroke-linejoin",
    "stroke-miterlimit", "stroke-dasharray", "stroke-dashoffset",
    "color", "opacity", "visibility", "display", "paint-order", "vector-effect",
    "clip-path", "clip-rule", "mask", "filter", "mix-blend-mode", "isolation",
    // Gradients & patterns
    "offset", "stop-color", "stop-opacity", "fx", "fy", "fr",
    // Text
    "dx", "dy", "rotate", "font-size", "font-weight", "font-style",
    "letter-spacing", "word-spacing", "text-anchor", "dominant-baseline", "baseline-shift",
    // Safe Readme filter primitives
    "stddeviation", "flood-color", "flood-opacity", "values", "k1", "k2", "k3", "k4", "result",
)

private val readmeUrlBearingAttributes = setOf("fill", "stroke", "clip-path", "mask", "filter")

private const val MAX_SMIL_ANIMATIONS = 1_024
private const val MAX_SMIL_VALUES = 256
private const val MAX_SMIL_INTERVALS_PER_ANIMATION = 128
private const val MAX_SMIL_INSTANCE_TIMES = 256
private const val MAX_SMIL_TIMING_TOKENS = 64
private const val MAX_SMIL_SYNCBASE_PASSES = 16

internal enum class SmilCalcMode { Discrete, Linear, Paced, Spline }
internal enum class SmilFillMode { Remove, Freeze }
internal enum class SmilRestartMode { Always, WhenNotActive, Never }
internal enum class SmilAttributeType { Auto, Css, Xml }

internal sealed interface SmilDuration {
    data class Finite(val seconds: Double) : SmilDuration
    data object Indefinite : SmilDuration
}

internal sealed interface SmilRepeatCount {
    data class Finite(val count: Double) : SmilRepeatCount
    data object Indefinite : SmilRepeatCount
}

internal sealed interface SmilTimeSpec {
    data class Offset(val seconds: Double) : SmilTimeSpec
    data object Indefinite : SmilTimeSpec
    data class Syncbase(val targetId: String, val onEnd: Boolean, val offsetSeconds: Double) : SmilTimeSpec
    data class Event(val targetId: String?, val eventName: String, val offsetSeconds: Double) : SmilTimeSpec
    data class Repeat(val targetId: String?, val repeatIndex: Int, val offsetSeconds: Double) : SmilTimeSpec
}

internal class SmilCubicSpline(
    val x1: Double,
    val y1: Double,
    val x2: Double,
    val y2: Double,
) {
    fun evaluate(t: Double): Double {
        if (t <= 0.0) return 0.0
        if (t >= 1.0) return 1.0
        if (x1 == y1 && x2 == y2) return t
        // Solve x(u) = 3*(1-u)^2*u*x1 + 3*(1-u)*u^2*x2 + u^3 = t via Newton-Raphson + bisection fallback.
        var low = 0.0
        var high = 1.0
        var u = t
        for (iteration in 0 until 12) {
            val inv = 1.0 - u
            val xu = 3.0 * inv * inv * u * x1 + 3.0 * inv * u * u * x2 + u * u * u
            val err = xu - t
            if (abs(err) < 1e-7) break
            if (err < 0.0) low = u else high = u
            val dx = 3.0 * inv * inv * x1 + 6.0 * inv * u * (x2 - x1) + 3.0 * u * u * (1.0 - x2)
            u = if (abs(dx) > 1e-6) {
                val next = u - err / dx
                if (next > low && next < high) next else (low + high) * 0.5
            } else {
                (low + high) * 0.5
            }
        }
        val inv = 1.0 - u
        return 3.0 * inv * inv * u * y1 + 3.0 * inv * u * u * y2 + u * u * u
    }
}

internal enum class SmilMotionRotateMode { Fixed, Auto, AutoReverse }

internal class SmilAnimationSpec(
    val index: Int,
    val id: String?,
    val tag: String,
    val node: SvgNode,
    val target: SvgNode,
    val attributeName: String?,
    val attributeType: SmilAttributeType,
    val beginSpecs: List<SmilTimeSpec>,
    val endSpecs: List<SmilTimeSpec>,
    val dur: SmilDuration,
    val minSeconds: Double,
    val maxSeconds: Double?,
    val repeatCount: SmilRepeatCount?,
    val repeatDur: SmilDuration?,
    val fill: SmilFillMode,
    val restart: SmilRestartMode,
    val calcMode: SmilCalcMode,
    val additiveSum: Boolean,
    val accumulateSum: Boolean,
    val valuesList: List<String>?,
    val fromValue: String?,
    val toValue: String?,
    val byValue: String?,
    val keyTimes: List<Double>?,
    val keySplines: List<SmilCubicSpline>?,
    val keyPoints: List<Double>?,
    val transformType: String,
    val motionPathAttr: String?,
    val mpathNode: SvgNode?,
    val motionRotateMode: SmilMotionRotateMode,
    val motionRotateAngle: Float,
)

internal class SmilEventTrigger(
    val targetId: String?,
    val targetNode: SvgNode?,
    val eventName: String,
    val timestampSeconds: Double,
)

internal class SmilDocumentPlan(
    val specs: List<SmilAnimationSpec>,
    val isAnimated: Boolean,
    val durationMillis: Long?,
)

internal class SmilEvaluatedSample(
    private val nodeXmlAttributes: Map<SvgNode, Map<String, String>>,
    private val nodeCssOverrides: Map<SvgNode, Map<String, String>>,
    private val nodeAllAttributes: Map<SvgNode, Map<String, String>>,
    private val nodeSupplementalTransforms: Map<SvgNode, Matrix>,
    private val nodeMotionMatrices: Map<SvgNode, Matrix>,
) {
    val isEmpty: Boolean
        get() = nodeAllAttributes.isEmpty() && nodeSupplementalTransforms.isEmpty() && nodeMotionMatrices.isEmpty()

    fun xmlAttributesFor(node: SvgNode): Map<String, String>? = nodeXmlAttributes[node]
    fun cssOverridesFor(node: SvgNode): Map<String, String>? = nodeCssOverrides[node]
    fun attribute(node: SvgNode, name: String): String? = nodeAllAttributes[node]?.get(name)
    fun getOrNode(node: SvgNode, name: String): String? = nodeAllAttributes[node]?.get(name) ?: node[name]
    fun supplementalTransform(node: SvgNode): Matrix? = nodeSupplementalTransforms[node]
    fun motionMatrix(node: SvgNode): Matrix? = nodeMotionMatrices[node]

    companion object {
        val Empty = SmilEvaluatedSample(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap())
    }
}

/**
 * Validates `<animate*>`, `<set>`, and `<mpath>` attributes strictly in [SvgInput.Readme] mode during XML parsing.
 * Throws [IllegalArgumentException] if any prohibited attribute target or non-local URL is encountered.
 */
internal fun validateReadmeSmilElement(
    name: String,
    attributes: Map<String, String>,
    addLocalRef: (attribute: String, id: String) -> Unit,
) {
    attributes["href"]?.let { href ->
        val localId = requireNotNull(svgHref(href)) { "Readme SMIL href must be a local #id fragment" }
        addLocalRef("href", localId)
    }
    if (name == "mpath") return

    if (name != "animateMotion") {
        val attrName = attributes["attributeName"]?.trim()
        require(!attrName.isNullOrEmpty()) { "Readme SMIL <$name> requires attributeName" }
        val lower = attrName.lowercase()
        require(lower in readmeAllowedAnimatedAttributes) {
            "Readme SMIL forbids animating '$attrName'"
        }
        if (name == "animateTransform") {
            require(lower == "transform" || lower == "gradienttransform" || lower == "patterntransform") {
                "Readme <animateTransform> can only animate transform attributes"
            }
        }
    }

    // Inspect animated value attributes (`from`, `to`, `by`, `values`) to block CSS backslash escapes
    // (such as `\75rl(...)`) and ensure only local `#id` references on safe paint/effect properties.
    for (valueKey in listOf("from", "to", "by", "values")) {
        val raw = attributes[valueKey] ?: continue
        require('\\' !in raw) { "Readme SMIL value forbids backslash escapes" }
        if (!raw.contains("url(", ignoreCase = true)) continue
        val attrLower = attributes["attributeName"]?.trim()?.lowercase().orEmpty()
        require(attrLower in readmeUrlBearingAttributes) {
            "Readme SMIL url() only allowed on paint/effect properties"
        }
        val items = if (valueKey == "values") splitSmilSemicolonList(raw) else listOf(raw.trim())
        for (item in items) {
            if (item.contains("url(", ignoreCase = true)) {
                val id = requireNotNull(extractReadmeLocalPaintId(item, allowFallback = attrLower == "fill" || attrLower == "stroke")) {
                    "Readme SMIL url() must target a local #id"
                }
                addLocalRef(attrLower, id)
            }
        }
    }
}

private val readmeSmilLocalPaint = Regex(
    "url\\(\\s*(?:(['\"])\\s*#([^\"'<>\\\\()\\p{C}]+?)\\s*\\1|#([^\\p{C}\\p{Z}\"'<>\\\\()]+))\\s*\\)(?:\\s*([a-z]+|#[0-9a-f]+|(?:rgba?|hsla?)\\([0-9.,%+\\s-]+\\)))?",
    RegexOption.IGNORE_CASE,
)

private fun extractReadmeLocalPaintId(value: String, allowFallback: Boolean): String? {
    val match = readmeSmilLocalPaint.matchEntire(value.trim()) ?: return null
    if (!allowFallback && match.groups[4] != null) return null
    val rawId = match.groupValues[2].ifEmpty { match.groupValues[3] }
    return svgHref("#$rawId")
}

internal fun compileSmilDocumentPlan(document: SvgDocument, input: SvgInput): SmilDocumentPlan {
    val readme = input == SvgInput.Readme
    val specs = ArrayList<SmilAnimationSpec>()

    fun walk(node: SvgNode, parent: SvgNode?) {
        if (!node.isXhtml && node.name in smilActiveAnimationElements) {
            if (specs.size < MAX_SMIL_ANIMATIONS) {
                parseSmilAnimationNode(specs.size, node, parent, document, readme)?.let(specs::add)
            }
            return
        }
        // Do not activate animations declared inside inert/definition-only <defs>?
        //Wait: in SVG / SMIL, <animate href="#target"> IS frequently placed inside <defs>!
        // Whereas an <animate> WITHOUT href inside <defs> targets `<defs>` (which is non-drawing) or a template shape inside `<defs>` (like `<linearGradient><stop><animate .../></stop></linearGradient>` or `<rect id="t">` used by `<use>`!).
        // So we MUST walk into `<defs>` and all SVG elements!
        for (child in node.children) {
            if (child.name != "#text") walk(child, node)
        }
    }
    walk(document.root, null)

    if (specs.isEmpty()) {
        return SmilDocumentPlan(emptyList(), isAnimated = false, durationMillis = 0L)
    }

    val durationMillis = computePlanFiniteDurationMillis(specs)
    return SmilDocumentPlan(specs, isAnimated = true, durationMillis = durationMillis)
}

private fun parseSmilAnimationNode(
    index: Int,
    node: SvgNode,
    parent: SvgNode?,
    document: SvgDocument,
    readme: Boolean,
): SmilAnimationSpec? {
    if (!node.passesRenderingConditions()) return null
    val href = node["href"]
    val target = if (href != null) {
        val targetId = svgHref(href) ?: return null
        document.ids[targetId] ?: return null
    } else {
        parent ?: return null
    }
    if (target.isXhtml || target.name in smilAnimationElements) return null

    val tag = node.name
    val attributeName: String?
    if (tag == "animateMotion") {
        attributeName = null
    } else {
        val rawAttr = node["attributeName"]?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val lower = rawAttr.lowercase()
        if (lower.startsWith("on")) return null
        if (readme && lower !in readmeAllowedAnimatedAttributes) return null
        if (tag == "animateTransform" &&
            lower != "transform" && lower != "gradienttransform" && lower != "patterntransform"
        ) {
            return null
        }
        attributeName = rawAttr
    }

    val attributeType = when (node["attributeType"]?.trim()?.lowercase()) {
        "css" -> SmilAttributeType.Css
        "xml" -> SmilAttributeType.Xml
        else -> SmilAttributeType.Auto
    }

    val beginSpecs = parseSmilTimingList(node["begin"], defaultZeroIfOmitted = true, allowEvents = !readme)
    if (beginSpecs.isEmpty()) return null
    val endSpecs = parseSmilTimingList(node["end"], defaultZeroIfOmitted = false, allowEvents = !readme)

    val dur: SmilDuration = when (val rawDur = node["dur"]?.trim()) {
        null, "" -> if (tag == "set") SmilDuration.Indefinite else return null
        "indefinite", "media" -> SmilDuration.Indefinite
        else -> {
            val sec = parseSmilClockSeconds(rawDur) ?: return null
            if (sec <= 0.0 || !sec.isFinite()) return null
            SmilDuration.Finite(sec)
        }
    }

    var minSeconds = node["min"]?.trim()?.let { raw ->
        if (raw.equals("media", true)) 0.0
        else parseSmilClockSeconds(raw)?.takeIf { it >= 0.0 && it.isFinite() } ?: 0.0
    } ?: 0.0

    val rawMax = node["max"]?.trim()
    var maxSeconds: Double? = when {
        rawMax.isNullOrEmpty() || rawMax.equals("indefinite", true) || rawMax.equals("media", true) -> null
        else -> parseSmilClockSeconds(rawMax)?.takeIf { it > 0.0 && it.isFinite() }
    }
    // SMIL 3.0 §5.4.3: if max < min, both min and max are ignored.
    if (maxSeconds != null && maxSeconds < minSeconds) {
        minSeconds = 0.0
        maxSeconds = null
    }

    val repeatCount: SmilRepeatCount? = node["repeatCount"]?.trim()?.takeIf(String::isNotEmpty)?.let { raw ->
        if (raw.equals("indefinite", true)) SmilRepeatCount.Indefinite
        else {
            val count = raw.toDoubleOrNull()
            if (count == null || !count.isFinite() || count <= 0.0) return null
            SmilRepeatCount.Finite(count)
        }
    }

    val repeatDur: SmilDuration? = node["repeatDur"]?.trim()?.takeIf(String::isNotEmpty)?.let { raw ->
        if (raw.equals("indefinite", true)) SmilDuration.Indefinite
        else {
            val sec = parseSmilClockSeconds(raw)
            if (sec == null || !sec.isFinite() || sec <= 0.0) return null
            SmilDuration.Finite(sec)
        }
    }

    val fill = when (node["fill"]?.trim()?.lowercase()) {
        "freeze" -> SmilFillMode.Freeze
        "remove", null, "" -> SmilFillMode.Remove
        else -> return null
    }

    val restart = when (node["restart"]?.trim()?.lowercase()) {
        "whennotactive" -> SmilRestartMode.WhenNotActive
        "never" -> SmilRestartMode.Never
        "always", null, "" -> SmilRestartMode.Always
        else -> return null
    }

    val calcMode = if (tag == "set") {
        SmilCalcMode.Discrete
    } else {
        when (node["calcMode"]?.trim()?.lowercase()) {
            "discrete" -> SmilCalcMode.Discrete
            "linear" -> SmilCalcMode.Linear
            "paced" -> SmilCalcMode.Paced
            "spline" -> SmilCalcMode.Spline
            null, "" -> if (tag == "animateMotion") SmilCalcMode.Paced else SmilCalcMode.Linear
            else -> return null
        }
    }

    val additiveSum = tag != "set" && node["additive"]?.trim().equals("sum", ignoreCase = true)
    val accumulateSum = tag != "set" && node["accumulate"]?.trim().equals("sum", ignoreCase = true)

    val valuesList = node["values"]?.let { raw ->
        val items = splitSmilSemicolonList(raw)
        if (items.isEmpty() || items.size > MAX_SMIL_VALUES) return null
        items
    }
    val fromValue = node["from"]?.trim()
    val toValue = node["to"]?.trim()
    val byValue = if (tag == "set") null else node["by"]?.trim()

    if (tag == "set") {
        if (toValue == null) return null
    } else if (tag != "animateMotion") {
        if (valuesList == null && toValue == null && byValue == null) return null
    }

    val keyTimes = node["keyTimes"]?.let { raw ->
        val nums = splitSmilSemicolonList(raw).map { it.toDoubleOrNull() ?: return null }
        if (nums.isEmpty() || nums.any { !it.isFinite() || it < 0.0 || it > 1.0 }) return null
        for (i in 1 until nums.size) if (nums[i] < nums[i - 1]) return null
        if (nums.first() != 0.0) return null
        if (calcMode != SmilCalcMode.Discrete && nums.size > 1 && nums.last() != 1.0) return null
        nums
    }

    val keySplines = node["keySplines"]?.let { raw ->
        val splines = splitSmilSemicolonList(raw).map { item ->
            val coords = item.trim().split(Regex("[\\s,]+")).filter(String::isNotEmpty).map { it.toDoubleOrNull() ?: return null }
            if (coords.size != 4 || coords.any { !it.isFinite() || it < 0.0 || it > 1.0 }) return null
            SmilCubicSpline(coords[0], coords[1], coords[2], coords[3])
        }
        splines
    }

    val keyPoints = if (tag == "animateMotion") {
        node["keyPoints"]?.let { raw ->
            val pts = splitSmilSemicolonList(raw).map { it.toDoubleOrNull() ?: return null }
            if (pts.isEmpty() || pts.any { !it.isFinite() || it < 0.0 || it > 1.0 }) return null
            pts
        }
    } else null

    val transformType = if (tag == "animateTransform") {
        val rawType = node["type"]?.trim()?.lowercase() ?: "translate"
        if (rawType !in setOf("translate", "scale", "rotate", "skewx", "skewy")) return null
        rawType
    } else ""

    var mpathNode: SvgNode? = null
    var motionRotateMode = SmilMotionRotateMode.Fixed
    var motionRotateAngle = 0f
    val motionPathAttr = if (tag == "animateMotion") {
        mpathNode = node.children.firstOrNull { !it.isXhtml && it.name == "mpath" }
        val p = node["path"]
        if (mpathNode == null && p == null && valuesList == null && toValue == null && byValue == null) return null
        val rotRaw = node["rotate"]?.trim()?.lowercase()
        when (rotRaw) {
            null, "" -> Unit
            "auto" -> motionRotateMode = SmilMotionRotateMode.Auto
            "auto-reverse" -> motionRotateMode = SmilMotionRotateMode.AutoReverse
            else -> {
                val deg = rotRaw.removeSuffix("deg").toFloatOrNull() ?: return null
                if (!deg.isFinite()) return null
                motionRotateAngle = deg
            }
        }
        p
    } else null

    val id = node["id"] ?: node["xml:id"]
    return SmilAnimationSpec(
        index = index,
        id = id,
        tag = tag,
        node = node,
        target = target,
        attributeName = attributeName,
        attributeType = attributeType,
        beginSpecs = beginSpecs,
        endSpecs = endSpecs,
        dur = dur,
        minSeconds = minSeconds,
        maxSeconds = maxSeconds,
        repeatCount = repeatCount,
        repeatDur = repeatDur,
        fill = fill,
        restart = restart,
        calcMode = calcMode,
        additiveSum = additiveSum,
        accumulateSum = accumulateSum,
        valuesList = valuesList,
        fromValue = fromValue,
        toValue = toValue,
        byValue = byValue,
        keyTimes = keyTimes,
        keySplines = keySplines,
        keySplines?.let { keyPoints } ?: keyPoints,
        transformType = transformType,
        motionPathAttr = motionPathAttr,
        mpathNode = mpathNode,
        motionRotateMode = motionRotateMode,
        motionRotateAngle = motionRotateAngle,
    )
}

internal fun splitSmilSemicolonList(raw: String): List<String> {
    val parts = raw.split(';')
    val trimmed = parts.map { it.trim() }
    // SMIL allows a trailing semicolon without adding an empty trailing value.
    return if (trimmed.size > 1 && trimmed.last().isEmpty()) trimmed.dropLast(1) else trimmed
}

private fun parseSmilTimingList(raw: String?, defaultZeroIfOmitted: Boolean, allowEvents: Boolean): List<SmilTimeSpec> {
    if (raw == null || raw.isBlank()) {
        return if (defaultZeroIfOmitted) listOf(SmilTimeSpec.Offset(0.0)) else emptyList()
    }
    val items = splitSmilSemicolonList(raw)
    val result = ArrayList<SmilTimeSpec>(minOf(items.size, MAX_SMIL_TIMING_TOKENS))
    for (item in items) {
        if (item.isEmpty()) continue
        if (result.size >= MAX_SMIL_TIMING_TOKENS) break
        val spec = parseSingleSmilTimeSpec(item, allowEvents) ?: continue
        result.add(spec)
    }
    return result
}

private val smilEventNames = setOf(
    "click", "mousedown", "mouseup", "mouseover", "mouseout", "mouseenter", "mouseleave", "mousemove",
    "focus", "blur", "focusin", "focusout",
)

private fun parseSingleSmilTimeSpec(token: String, allowEvents: Boolean): SmilTimeSpec? {
    val trimmed = token.trim()
    if (trimmed.equals("indefinite", ignoreCase = true)) return SmilTimeSpec.Indefinite
    if (trimmed.startsWith("wallclock(", ignoreCase = true) || trimmed.startsWith("accessKey(", ignoreCase = true)) {
        return null
    }
    // Check plain signed clock value first: `[+-]?<clock-val>`
    parseSignedSmilClockSeconds(trimmed)?.let { return SmilTimeSpec.Offset(it) }

    // Otherwise `<id-value>.<symbol>[+-<clock>]` or `<symbol>[+-<clock>]`
    // Note: escaped dots `\.` can appear in SMIL IDs, handle unescaped `.` separator.
    var dotIndex = -1
    var i = 0
    while (i < trimmed.length) {
        val ch = trimmed[i]
        if (ch == '\\' && i + 1 < trimmed.length) {
            i += 2
            continue
        }
        if (ch == '.') {
            dotIndex = i
            break
        }
        if (ch == '+' || ch == '-' || ch.isWhitespace()) break
        i++
    }

    val targetId: String?
    val remainder: String
    if (dotIndex >= 0) {
        targetId = unescapeSmilId(trimmed.substring(0, dotIndex).trim()).takeIf(String::isNotEmpty) ?: return null
        remainder = trimmed.substring(dotIndex + 1).trim()
    } else {
        targetId = null
        remainder = trimmed
    }

    // Split remainder into `<symbol>` (e.g. `begin`, `end`, `click`, `repeat(2)`) and optional `[+-] <clock>`
    var signIdx = -1
    var parenDepth = 0
    for (idx in remainder.indices) {
        when (val c = remainder[idx]) {
            '(' -> parenDepth++
            ')' -> if (parenDepth > 0) parenDepth--
            '+', '-' -> if (parenDepth == 0 && idx > 0) {
                signIdx = idx
                break
            }
        }
    }

    val symbol = (if (signIdx < 0) remainder else remainder.substring(0, signIdx)).trim()
    val offsetSeconds = if (signIdx < 0) 0.0 else {
        val sign = if (remainder[signIdx] == '-') -1.0 else 1.0
        val clockPart = remainder.substring(signIdx + 1).trim()
        val mag = parseSmilClockSeconds(clockPart) ?: return null
        sign * mag
    }

    val symbolLower = symbol.lowercase()
    return when {
        symbolLower == "begin" -> {
            val id = targetId ?: return null
            SmilTimeSpec.Syncbase(id, onEnd = false, offsetSeconds = offsetSeconds)
        }
        symbolLower == "end" -> {
            val id = targetId ?: return null
            SmilTimeSpec.Syncbase(id, onEnd = true, offsetSeconds = offsetSeconds)
        }
        symbolLower.startsWith("repeat(") && symbolLower.endsWith(")") -> {
            val count = symbolLower.substring(7, symbolLower.lastIndex).trim().toIntOrNull() ?: return null
            if (count < 1) return null
            SmilTimeSpec.Repeat(targetId, count, offsetSeconds)
        }
        symbolLower in smilEventNames -> {
            if (!allowEvents) null else SmilTimeSpec.Event(targetId, normalizeSmilEventName(symbolLower), offsetSeconds)
        }
        else -> null
    }
}

private fun normalizeSmilEventName(name: String): String = when (name) {
    "mouseenter" -> "mouseover"
    "mouseleave" -> "mouseout"
    "focusin" -> "focus"
    "focusout" -> "blur"
    else -> name
}

private fun unescapeSmilId(raw: String): String {
    if ('\\' !in raw) return raw
    return buildString(raw.length) {
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '\\' && i + 1 < raw.length) i++
            append(raw[i++])
        }
    }
}

private fun parseSignedSmilClockSeconds(raw: String): Double? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val sign: Double
    val body: String
    when (trimmed[0]) {
        '+' -> {
            sign = 1.0
            body = trimmed.substring(1).trimStart()
        }
        '-' -> {
            sign = -1.0
            body = trimmed.substring(1).trimStart()
        }
        else -> {
            sign = 1.0
            body = trimmed
        }
    }
    val mag = parseSmilClockSeconds(body) ?: return null
    return sign * mag
}

/**
 * Parses a non-negative SMIL 3.0 clock value (`Full-clock-val`, `Partial-clock-val`, or `Timecount-val`) in seconds.
 */
internal fun parseSmilClockSeconds(raw: String): Double? {
    val s = raw.trim()
    if (s.isEmpty() || s[0] == '+' || s[0] == '-') return null
    if (':' in s) {
        val parts = s.split(':')
        if (parts.size !in 2..3) return null
        if (parts.size == 3) {
            val hours = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            if (parts[1].length != 2) return null
            val mins = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            val secStr = parts[2]
            val dot = secStr.indexOf('.')
            val wholeLen = if (dot < 0) secStr.length else dot
            if (wholeLen != 2) return null
            val secs = secStr.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 && it < 60.0 } ?: return null
            return hours * 3600.0 + mins * 60.0 + secs
        } else {
            if (parts[0].length != 2) return null
            val mins = parts[0].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            val secStr = parts[1]
            val dot = secStr.indexOf('.')
            val wholeLen = if (dot < 0) secStr.length else dot
            if (wholeLen != 2) return null
            val secs = secStr.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 && it < 60.0 } ?: return null
            return mins * 60.0 + secs
        }
    }
    val lower = s.lowercase()
    val (numPart, factor) = when {
        lower.endsWith("ms") -> s.dropLast(2).trimEnd() to 0.001
        lower.endsWith("min") -> s.dropLast(3).trimEnd() to 60.0
        lower.endsWith("h") -> s.dropLast(1).trimEnd() to 3600.0
        lower.endsWith("s") -> s.dropLast(1).trimEnd() to 1.0
        else -> s to 1.0
    }
    if (numPart.isEmpty() || numPart[0] == '+' || numPart[0] == '-') return null
    val num = numPart.toDoubleOrNull() ?: return null
    if (!num.isFinite() || num < 0.0) return null
    return (num * factor).takeIf(Double::isFinite)
}

private class SmilInterval(
    val begin: Double,
    val end: Double, // Double.POSITIVE_INFINITY if indefinite active duration
    val simpleDur: Double, // Double.POSITIVE_INFINITY if dur="indefinite"
    val naturalActiveDur: Double = end - begin, // duration before `min` extension (SMIL 3.0 §5.4.3)
) {
    override fun equals(other: Any?): Boolean =
        other is SmilInterval && begin == other.begin && end == other.end &&
            simpleDur == other.simpleDur && naturalActiveDur == other.naturalActiveDur

    override fun hashCode(): Int =
        ((begin.hashCode() * 31 + end.hashCode()) * 31 + simpleDur.hashCode()) * 31 + naturalActiveDur.hashCode()
}

private fun computePlanFiniteDurationMillis(specs: List<SmilAnimationSpec>): Long? {
    for (spec in specs) {
        if (spec.beginSpecs.any { it is SmilTimeSpec.Event }) return null
    }
    var remainingBudget = SVG_MAX_WORK * 4
    val intervalsBySpec = resolveSmilIntervals(specs, horizonSeconds = 86_400.0, events = emptyList()) { work ->
        remainingBudget -= work
        require(remainingBudget >= 0) { "SVG SMIL timeline resolution exceeds limits" }
    }
    var maxEnd = 0.0
    var hasAnyInterval = false
    for (spec in specs) {
        val list = intervalsBySpec[spec.index].orEmpty()
        for (interval in list) {
            hasAnyInterval = true
            if (!interval.end.isFinite() || interval.end >= 86_400.0) return null
            if (interval.end > maxEnd) maxEnd = interval.end
        }
    }
    if (!hasAnyInterval) return 0L
    return (maxEnd * 1000.0).roundToLong().coerceAtLeast(0L)
}

/** Returns when every SMIL interval has ended given [events], 0 when none started, or null when indefinite. */
internal fun smilActiveUntilMillis(plan: SmilDocumentPlan, events: List<SmilEventTrigger>): Long? {
    if (!plan.isAnimated) return 0L
    val horizon = (events.maxOfOrNull { it.timestampSeconds } ?: 0.0) + 86_400.0
    var end = 0.0
    var remainingBudget = SVG_MAX_WORK * 4
    for (intervals in resolveSmilIntervals(plan.specs, horizon, events) { work ->
        remainingBudget -= work
        require(remainingBudget >= 0) { "SVG SMIL timeline resolution exceeds limits" }
    }) {
        for (interval in intervals) {
            if (!interval.end.isFinite()) return null
            end = maxOf(end, interval.end)
        }
    }
    return (end * 1000.0).roundToLong().coerceAtLeast(0L)
}

private fun resolveSmilIntervals(
    specs: List<SmilAnimationSpec>,
    horizonSeconds: Double,
    events: List<SmilEventTrigger>,
    chargeWork: (Int) -> Unit = {},
): Array<List<SmilInterval>> {
    val byId = HashMap<String, SmilAnimationSpec>()
    for (spec in specs) {
        if (spec.id != null && spec.id !in byId) byId[spec.id] = spec
    }
    val current = Array<List<SmilInterval>>(specs.size) { emptyList() }
    val hasDependencies = specs.any { s ->
        s.beginSpecs.any { it is SmilTimeSpec.Syncbase || it is SmilTimeSpec.Repeat } ||
            s.endSpecs.any { it is SmilTimeSpec.Syncbase || it is SmilTimeSpec.Repeat }
    }
    val maxPasses = if (hasDependencies) MAX_SMIL_SYNCBASE_PASSES else 1
    for (pass in 0 until maxPasses) {
        var changed = false
        for (spec in specs) {
            chargeWork(1)
            val next = buildIntervalsForSpec(spec, byId, current, horizonSeconds, events, chargeWork)
            if (next != current[spec.index]) {
                current[spec.index] = next
                changed = true
            }
        }
        if (!changed) break
    }
    return current
}

private fun buildIntervalsForSpec(
    spec: SmilAnimationSpec,
    byId: Map<String, SmilAnimationSpec>,
    resolved: Array<List<SmilInterval>>,
    horizonSeconds: Double,
    events: List<SmilEventTrigger>,
    chargeWork: (Int) -> Unit,
): List<SmilInterval> {
    val beginTimes = collectInstanceTimes(spec, spec.beginSpecs, byId, resolved, events, chargeWork)
    if (beginTimes.isEmpty()) return emptyList()
    val endTimes = if (spec.endSpecs.isEmpty()) emptyList()
        else collectInstanceTimes(spec, spec.endSpecs, byId, resolved, events, chargeWork)

    val simpleDur = when (val d = spec.dur) {
        is SmilDuration.Finite -> d.seconds
        SmilDuration.Indefinite -> Double.POSITIVE_INFINITY
    }

    // Active duration from dur, repeatCount, repeatDur before end/min/max
    val naturalRepeatActiveDur: Double = run {
        var active = when (val rc = spec.repeatCount) {
            null -> if (spec.repeatDur != null) Double.POSITIVE_INFINITY else simpleDur
            SmilRepeatCount.Indefinite -> Double.POSITIVE_INFINITY
            is SmilRepeatCount.Finite -> if (simpleDur.isFinite()) simpleDur * rc.count else Double.POSITIVE_INFINITY
        }
        when (val rd = spec.repeatDur) {
            null -> Unit
            SmilDuration.Indefinite -> if (spec.repeatCount == null) active = Double.POSITIVE_INFINITY
            is SmilDuration.Finite -> active = minOf(active, rd.seconds)
        }
        active
    }

    // SMIL 3.0 §5.4.3: an unresolved event, syncbase, repeat, or `indefinite` end spec leaves the end
    // constraint open until an instance time occurs, allowing the interval to run up to its active duration.
    val allowsOpenEnd = spec.endSpecs.any {
        it is SmilTimeSpec.Indefinite || it is SmilTimeSpec.Event || it is SmilTimeSpec.Syncbase || it is SmilTimeSpec.Repeat
    }

    val result = ArrayList<SmilInterval>()
    var previousIntervalEnd = Double.NEGATIVE_INFINITY
    var hasStartedOnce = false
    var endIdx = 0

    for (b in beginTimes) {
        chargeWork(1)
        if (result.size >= MAX_SMIL_INTERVALS_PER_ANIMATION) break
        if (b > horizonSeconds + 1e-9 && result.isNotEmpty()) break
        if (spec.restart == SmilRestartMode.Never && hasStartedOnce) break
        if (spec.restart == SmilRestartMode.WhenNotActive && b < previousIntervalEnd - 1e-12) continue

        var activeEnd = if (naturalRepeatActiveDur.isFinite()) b + naturalRepeatActiveDur else Double.POSITIVE_INFINITY
        if (spec.endSpecs.isNotEmpty()) {
            while (endIdx < endTimes.size && endTimes[endIdx] < b) endIdx++
            val matchingEnd = if (endIdx < endTimes.size) endTimes[endIdx] else null
            if (matchingEnd == null) {
                if (!allowsOpenEnd) continue
            } else {
                activeEnd = minOf(activeEnd, matchingEnd)
            }
        }
        val unextendedActiveDur = activeEnd - b
        if (unextendedActiveDur.isNaN()) continue
        var activeDur = unextendedActiveDur
        if (activeDur < spec.minSeconds) activeDur = spec.minSeconds
        if (spec.maxSeconds != null && activeDur > spec.maxSeconds) activeDur = spec.maxSeconds
        activeEnd = if (activeDur.isFinite()) b + activeDur else Double.POSITIVE_INFINITY

        //Under restart="always", an earlier interval still active at `b` is cut short at `b`!
        if (spec.restart == SmilRestartMode.Always && result.isNotEmpty()) {
            val last = result.last()
            if (b >= last.begin && b < last.end) {
                result[result.lastIndex] = SmilInterval(last.begin, b, last.simpleDur, minOf(last.naturalActiveDur, b - last.begin))
            }
        }

        result.add(SmilInterval(b, activeEnd, simpleDur, minOf(unextendedActiveDur, activeDur)))
        previousIntervalEnd = activeEnd
        hasStartedOnce = true
    }
    return result
}

private fun collectInstanceTimes(
    owner: SmilAnimationSpec,
    timeSpecs: List<SmilTimeSpec>,
    byId: Map<String, SmilAnimationSpec>,
    resolved: Array<List<SmilInterval>>,
    events: List<SmilEventTrigger>,
    chargeWork: (Int) -> Unit,
): List<Double> {
    val times = ArrayList<Double>(minOf(timeSpecs.size * 2, MAX_SMIL_INSTANCE_TIMES))
    fun addTime(t: Double): Boolean {
        if (!t.isFinite()) return true
        times.add(t)
        return times.size < MAX_SMIL_INSTANCE_TIMES
    }
    outer@ for (ts in timeSpecs) {
        chargeWork(1)
        when (ts) {
            is SmilTimeSpec.Offset -> if (!addTime(ts.seconds)) break@outer
            SmilTimeSpec.Indefinite -> Unit
            is SmilTimeSpec.Syncbase -> {
                val dep = byId[ts.targetId] ?: continue
                for (interval in resolved[dep.index]) {
                    chargeWork(1)
                    val base = if (ts.onEnd) interval.end else interval.begin
                    if (base.isFinite() && !addTime(base + ts.offsetSeconds)) break@outer
                }
            }
            is SmilTimeSpec.Repeat -> {
                val dep = if (ts.targetId == null) owner else byId[ts.targetId] ?: continue
                for (interval in resolved[dep.index]) {
                    chargeWork(1)
                    if (!interval.simpleDur.isFinite() || interval.simpleDur <= 0.0) continue
                    val repeatTime = interval.begin + interval.simpleDur * ts.repeatIndex
                    if (repeatTime < interval.end - 1e-9) {
                        if (!addTime(repeatTime + ts.offsetSeconds)) break@outer
                    }
                }
            }
            is SmilTimeSpec.Event -> {
                for (ev in events) {
                    if (ev.eventName != ts.eventName) continue
                    val matchesTarget = if (ts.targetId != null) {
                        ev.targetId == ts.targetId
                    } else {
                        ev.targetNode === owner.target || (owner.target["id"] != null && ev.targetId == owner.target["id"])
                    }
                    if (matchesTarget) {
                        chargeWork(1)
                        if (!addTime(ev.timestampSeconds + ts.offsetSeconds)) break@outer
                    }
                }
            }
        }
    }
    if (times.size <= 1) return times
    times.sort()
    val dedup = ArrayList<Double>(times.size)
    for (t in times) {
        if (dedup.isEmpty() || abs(t - dedup.last()) > 1e-9) dedup.add(t)
    }
    return dedup
}

private class ActiveSampleState(
    val spec: SmilAnimationSpec,
    val activationTime: Double,
    val repeatIteration: Long, // 0-based current simple duration iteration k
    val simpleProgress: Double, // f in [0.0, 1.0]
    val isFrozenAtExactRepeatEnd: Boolean,
)

/**
 * Evaluates all SMIL animations in [plan] at [sampleTimeMillis] (plus optional interactive [events]),
 * charging work against [workBudget] and returning per-node animated attribute & transform overrides.
 */
internal fun evaluateSmilAnimations(
    plan: SmilDocumentPlan,
    sampleTimeMillis: Long,
    viewport: SvgViewport,
    events: List<SmilEventTrigger> = emptyList(),
    shapeResolver: (SvgNode) -> ResolvedMotionPath?,
    chargeWork: (Int) -> Unit,
): SmilEvaluatedSample {
    if (!plan.isAnimated || plan.specs.isEmpty()) return SmilEvaluatedSample.Empty
    val t = (sampleTimeMillis.coerceAtLeast(0L)).toDouble() / 1000.0
    chargeWork(plan.specs.size)

    val intervalsBySpec = resolveSmilIntervals(plan.specs, horizonSeconds = t + 1.0, events = events, chargeWork = chargeWork)

    // Determine active or frozen state for each animation at time t.
    val activeStates = ArrayList<ActiveSampleState>(plan.specs.size)
    for (spec in plan.specs) {
        val intervals = intervalsBySpec[spec.index]
        if (intervals.isEmpty()) continue
        var chosen: SmilInterval? = null
        var isActiveNow = false
        for (interval in intervals) {
            if (interval.begin > t) break
            // Active interval is [begin, end)
            if (t >= interval.begin && t < interval.end) {
                chosen = interval
                isActiveNow = true
            } else if (t >= interval.end) {
                // Finished interval: eligible only if fill="freeze" (and superseded if a later interval started <= t)
                chosen = if (spec.fill == SmilFillMode.Freeze) interval else null
                isActiveNow = false
            }
        }
        val interval = chosen ?: continue
        val elapsed = (t - interval.begin).coerceAtLeast(0.0)
        val activeDur = interval.end - interval.begin
        val sampleDur = minOf(activeDur, interval.naturalActiveDur).coerceAtLeast(0.0)
        val simpleDur = interval.simpleDur
        // When `min` extends the active duration past `naturalActiveDur`, SMIL 3.0 §5.4.3 holds the end value.
        val holdingPastNatural = isActiveNow && interval.naturalActiveDur.isFinite() && elapsed >= interval.naturalActiveDur

        val state = if (!simpleDur.isFinite() || simpleDur <= 0.0) {
            ActiveSampleState(spec, interval.begin, repeatIteration = 0L, simpleProgress = 0.0, isFrozenAtExactRepeatEnd = false)
        } else if (isActiveNow && !holdingPastNatural) {
            val ratio = elapsed / simpleDur
            if (!ratio.isFinite()) {
                ActiveSampleState(spec, interval.begin, repeatIteration = 0L, simpleProgress = 0.0, isFrozenAtExactRepeatEnd = false)
            } else {
                val whole = floor(ratio)
                val k = if (whole >= Long.MAX_VALUE.toDouble()) Long.MAX_VALUE else whole.toLong().coerceAtLeast(0L)
                val f = (ratio - whole).coerceIn(0.0, 1.0)
                ActiveSampleState(spec, interval.begin, k, f, isFrozenAtExactRepeatEnd = false)
            }
        } else {
            // Frozen at sampleDur >= 0 (or held past naturalActiveDur by `min`)
            val totalSimple = sampleDur / simpleDur
            if (!totalSimple.isFinite()) {
                ActiveSampleState(spec, interval.begin, repeatIteration = 0L, simpleProgress = 1.0, isFrozenAtExactRepeatEnd = true)
            } else if (totalSimple >= 9e15) {
                ActiveSampleState(spec, interval.begin, repeatIteration = Long.MAX_VALUE, simpleProgress = 1.0, isFrozenAtExactRepeatEnd = true)
            } else {
                val rounded = totalSimple.roundToLong()
                if (sampleDur > 0.0 && abs(totalSimple - rounded.toDouble()) <= 1e-7 && rounded >= 1L) {
                    // SMIL 3.0 §5.4.5: Freezing at an exact integer multiple k of simpleDur freezes at the end (f=1.0) of iteration k-1.
                    ActiveSampleState(spec, interval.begin, (rounded - 1L).coerceAtLeast(0L), 1.0, isFrozenAtExactRepeatEnd = true)
                } else {
                    val whole = floor(totalSimple)
                    val k = whole.toLong().coerceAtLeast(0L)
                    val f = (totalSimple - whole).coerceIn(0.0, 1.0)
                    ActiveSampleState(spec, interval.begin, k, f, isFrozenAtExactRepeatEnd = false)
                }
            }
        }
        activeStates.add(state)
    }

    if (activeStates.isEmpty()) return SmilEvaluatedSample.Empty

    // SMIL Sandwich Model: sort by (activationTime ASC, documentOrderIndex ASC) so later-activated or later-declared
    // animations sit higher in the sandwich (replacing or adding onto lower ones).
    activeStates.sortWith { a, b ->
        val cmp = a.activationTime.compareTo(b.activationTime)
        if (cmp != 0) cmp else a.spec.index.compareTo(b.spec.index)
    }

    val xmlAttrOverrides = HashMap<SvgNode, MutableMap<String, String>>()
    val cssStyleOverrides = HashMap<SvgNode, MutableMap<String, String>>()
    val allAttrOverrides = HashMap<SvgNode, MutableMap<String, String>>()
    val transformOverrides = HashMap<SvgNode, Matrix>()
    val motionOverrides = HashMap<SvgNode, Matrix>()

    fun recordOverride(target: SvgNode, attr: String, value: String, attrType: SmilAttributeType) {
        allAttrOverrides.getOrPut(target, ::HashMap)[attr] = value
        val isCssTarget = when (attrType) {
            SmilAttributeType.Xml -> false
            SmilAttributeType.Css -> true
            SmilAttributeType.Auto -> isCssAnimatableProperty(attr)
        }
        if (isCssTarget) {
            cssStyleOverrides.getOrPut(target, ::HashMap)[attr] = value
        } else {
            xmlAttrOverrides.getOrPut(target, ::HashMap)[attr] = value
        }
    }

    // Group states by target node
    var idx = 0
    while (idx < activeStates.size) {
        val state = activeStates[idx++]
        val spec = state.spec
        chargeWork(2)
        when (spec.tag) {
            "animateMotion" -> {
                evaluateAnimateMotion(state, viewport, shapeResolver)?.let { motionMat ->
                    val existing = motionOverrides[spec.target]
                    if (existing != null && spec.additiveSum) {
                        existing.preConcat(motionMat)
                    } else {
                        motionOverrides[spec.target] = motionMat
                    }
                }
            }
            "animateTransform" -> {
                val attr = spec.attributeName ?: "transform"
                val isPaintTransform = attr.equals("gradientTransform", true) || attr.equals("patternTransform", true)
                if (isPaintTransform) {
                    val currentBase = allAttrOverrides[spec.target]?.get(attr) ?: spec.target[attr]
                    evaluateAnimateTransformString(state, currentBase)?.let { nextTransformStr ->
                        recordOverride(spec.target, attr, nextTransformStr, SmilAttributeType.Xml)
                    }
                } else {
                    val implicitBy = spec.valuesList == null && spec.toValue == null && spec.fromValue == null && spec.byValue != null
                    evaluateAnimateTransformMatrix(state)?.let { mat ->
                        val existing = transformOverrides[spec.target]
                        if (existing != null && (spec.additiveSum || implicitBy)) {
                            existing.preConcat(mat)
                        } else if (!spec.additiveSum && !implicitBy) {
                            // additive="replace" on <animateTransform> replaces the host's base XML & CSS `transform`!
                            recordOverride(spec.target, "transform", "none", SmilAttributeType.Css)
                            transformOverrides[spec.target] = mat
                        } else {
                            transformOverrides[spec.target] = mat
                        }
                    }
                }
            }
            "set" -> {
                val attr = spec.attributeName ?: continue
                val toVal = spec.toValue ?: continue
                recordOverride(spec.target, attr, toVal, spec.attributeType)
            }
            "animate", "animateColor" -> {
                val attr = spec.attributeName ?: continue
                val inlineStyleBase = if (spec.attributeType != SmilAttributeType.Xml && isCssAnimatableProperty(attr)) {
                    extractInlineStyleProperty(spec.target["style"], attr)
                } else null
                val currentBase = allAttrOverrides[spec.target]?.get(attr)
                    ?: inlineStyleBase
                    ?: spec.target[attr]
                    ?: extractInlineStyleProperty(spec.target["style"], attr)
                    ?: defaultSmilBaseAttributeValue(spec.target, attr)
                evaluateValueAnimation(state, attr, currentBase)?.let { evaluated ->
                    recordOverride(spec.target, attr, evaluated, spec.attributeType)
                }
            }
        }
    }

    return SmilEvaluatedSample(xmlAttrOverrides, cssStyleOverrides, allAttrOverrides, transformOverrides, motionOverrides)
}

private val nonCssOnlyXmlSvgAttributes = setOf(
    "viewbox", "preserveaspectratio", "href", "xlink:href",
    "gradientunits", "gradienttransform", "spreadmethod", "fx", "fy", "fr",
    "patternunits", "patterncontentunits", "patterntransform",
    "clippathunits", "maskunits", "maskcontentunits", "filterunits", "primitiveunits",
    "markerunits", "markerwidth", "markerheight", "refx", "refy", "orient",
    "startoffset", "method", "spacing", "side", "textlength", "lengthadjust",
    "dx", "dy", "rotate", "offset", "stddeviation", "basefrequency", "numoctaves", "seed",
    "scale", "k1", "k2", "k3", "k4", "values", "tablevalues", "slope", "intercept", "amplitude", "exponent",
    "azimuth", "elevation", "pointsatx", "pointsaty", "pointsatz", "specularconstant", "specularexponent",
    "diffuseconstant", "surfacescale", "limitingconeangle", "radius", "order", "kernelmatrix", "divisor", "bias",
    "targetx", "targety", "pathlength",
)

private fun isCssAnimatableProperty(attr: String): Boolean {
    val lower = attr.lowercase()
    return lower !in nonCssOnlyXmlSvgAttributes && lower != "transform"
}

private fun extractInlineStyleProperty(inlineStyle: String?, property: String): String? {
    if (inlineStyle.isNullOrBlank()) return null
    val cursor = CssCursor(inlineStyle)
    var found: String? = null
    while (!cursor.ended) {
        val prop = cursor.until(":;").trim()
        if (cursor.take() != ':') continue
        val rawVal = cursor.until(";").trim()
        cursor.take()
        if (prop.equals(property, ignoreCase = true)) {
            val cleaned = rawVal.replace(Regex("![\\s]*important\\s*$", RegexOption.IGNORE_CASE), "").trim()
            if (cleaned.isNotEmpty()) found = cleaned
        }
    }
    return found
}

private fun defaultSmilBaseAttributeValue(node: SvgNode, attr: String): String = when (attr) {
    "opacity", "fill-opacity", "stroke-opacity", "stop-opacity", "flood-opacity", "stroke-width" -> "1"
    "x", "y", "cx", "cy", "r", "rx", "ry", "x1", "y1", "x2", "y2", "dx", "dy", "offset", "stroke-dashoffset" -> "0"
    "width" -> node["width"] ?: "0"
    "height" -> node["height"] ?: "0"
    "fill" -> if (node.name in smilAnimationElements) "" else "black"
    "stroke" -> "none"
    "color", "stop-color", "flood-color" -> "black"
    "visibility" -> "visible"
    "display" -> "inline"
    else -> ""
}

// --- Value & Keyframe Progress Helpers ---

private class SegmentProgress(val segIndex: Int, val localT: Double)

private fun computeSegmentProgress(
    count: Int,
    calcMode: SmilCalcMode,
    keyTimes: List<Double>?,
    keySplines: List<SmilCubicSpline>?,
    pacedFractions: List<Double>?,
    simpleProgress: Double,
    isFrozenAtEnd: Boolean,
): SegmentProgress {
    if (count <= 1) return SegmentProgress(0, 0.0)
    val f = simpleProgress.coerceIn(0.0, 1.0)
    if (calcMode == SmilCalcMode.Discrete) {
        if (isFrozenAtEnd || f >= 1.0) return SegmentProgress(count - 1, 0.0)
        val kt = keyTimes?.takeIf { it.size == count }
        if (kt != null) {
            var chosen = 0
            for (i in kt.indices) {
                if (f >= kt[i]) chosen = i else break
            }
            return SegmentProgress(chosen, 0.0)
        }
        val idx = floor(f * count).toInt().coerceIn(0, count - 1)
        return SegmentProgress(idx, 0.0)
    }

    val segments = count - 1
    val times: List<Double> = when {
        calcMode == SmilCalcMode.Paced && pacedFractions != null && pacedFractions.size == count -> pacedFractions
        keyTimes != null && keyTimes.size == count -> keyTimes
        else -> List(count) { it.toDouble() / segments }
    }

    if (f >= 1.0) return SegmentProgress(segments - 1, 1.0)
    if (f <= 0.0) return SegmentProgress(0, 0.0)

    var seg = 0
    for (i in 0 until segments) {
        if (f >= times[i] && f <= times[i + 1]) {
            seg = i
            if (f < times[i + 1]) break
        }
    }
    val t0 = times[seg]
    val t1 = times[seg + 1]
    val rawLocal = if (t1 <= t0) 1.0 else ((f - t0) / (t1 - t0)).coerceIn(0.0, 1.0)
    val easedLocal = if (calcMode == SmilCalcMode.Spline && keySplines != null && seg < keySplines.size) {
        keySplines[seg].evaluate(rawLocal)
    } else {
        rawLocal
    }
    return SegmentProgress(seg, easedLocal)
}

// --- <animate> / <animateColor> Interpolation ---

private sealed interface TypedAnimValue {
    data class NumWithUnit(val value: Double, val unit: String) : TypedAnimValue
    data class NumList(val numbers: DoubleArray, val commaSeparated: Boolean) : TypedAnimValue
    data class RgbaColor(val r: Double, val g: Double, val b: Double, val a: Double) : TypedAnimValue
    data class SvgPathCommands(val commands: List<PathCmd>) : TypedAnimValue
    data class DiscreteString(val text: String) : TypedAnimValue
}

internal class PathCmd(val verb: Char, val args: DoubleArray)

private val numberUnitRegex = Regex("^([+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?)([a-zA-Z%]*)$")

private fun parseTypedAnimValue(raw: String, attrName: String, darkMode: Boolean = false): TypedAnimValue {
    val trimmed = raw.trim()
    val lowerAttr = attrName.lowercase()

    // 1. Path data `d`
    if (lowerAttr == "d") {
        parseNormalizedSvgPathCommands(trimmed)?.let { return TypedAnimValue.SvgPathCommands(it) }
        return TypedAnimValue.DiscreteString(trimmed)
    }

    // 2. Color properties
    if (lowerAttr in setOf("fill", "stroke", "color", "stop-color", "flood-color", "lighting-color", "solid-color", "viewport-fill", "background-color")) {
        svgColor(trimmed, Color.BLACK, darkMode)?.let { argb ->
            return TypedAnimValue.RgbaColor(
                r = Color.red(argb).toDouble(),
                g = Color.green(argb).toDouble(),
                b = Color.blue(argb).toDouble(),
                a = Color.alpha(argb) / 255.0,
            )
        }
        return TypedAnimValue.DiscreteString(trimmed)
    }

    // 3. Single number + optional unit
    numberUnitRegex.matchEntire(trimmed)?.let { m ->
        val num = m.groupValues[1].toDoubleOrNull()
        if (num != null && num.isFinite()) {
            return TypedAnimValue.NumWithUnit(num, m.groupValues[2])
        }
    }

    // 4. Number list (`viewBox`, `points`, `stroke-dasharray`, `baseFrequency`, `stdDeviation`, `values`)
    if (lowerAttr in setOf("viewbox", "points", "stroke-dasharray", "stddeviation", "basefrequency", "dx", "dy", "rotate")) {
        parseDoubleList(trimmed)?.let { nums ->
            return TypedAnimValue.NumList(nums, commaSeparated = lowerAttr == "points")
        }
    }

    // 5. Fallback color check for custom or shorthand attributes
    svgColor(trimmed, Color.BLACK, darkMode)?.let { argb ->
        if (trimmed.startsWith('#') || trimmed.startsWith("rgb", true) || trimmed.startsWith("hsl", true)) {
            return TypedAnimValue.RgbaColor(
                r = Color.red(argb).toDouble(),
                g = Color.green(argb).toDouble(),
                b = Color.blue(argb).toDouble(),
                a = Color.alpha(argb) / 255.0,
            )
        }
    }

    return TypedAnimValue.DiscreteString(trimmed)
}

private fun parseDoubleList(raw: String): DoubleArray? {
    val tokens = raw.trim().split(Regex("[\\s,]+")).filter(String::isNotEmpty)
    if (tokens.isEmpty() || tokens.size > 2048) return null
    val result = DoubleArray(tokens.size)
    for (i in tokens.indices) {
        val v = tokens[i].toDoubleOrNull() ?: return null
        if (!v.isFinite()) return null
        result[i] = v
    }
    return result
}

private fun smilUnitsCompatible(a: String, b: String): Boolean {
    if (a.equals(b, ignoreCase = true)) return true
    val aIsPx = a.isEmpty() || a.equals("px", ignoreCase = true)
    val bIsPx = b.isEmpty() || b.equals("px", ignoreCase = true)
    return aIsPx && bIsPx
}

private fun canInterpolate(a: TypedAnimValue, b: TypedAnimValue): Boolean = when {
    a is TypedAnimValue.NumWithUnit && b is TypedAnimValue.NumWithUnit ->
        smilUnitsCompatible(a.unit, b.unit) || a.value == 0.0 || b.value == 0.0
    a is TypedAnimValue.NumList && b is TypedAnimValue.NumList -> a.numbers.size == b.numbers.size
    a is TypedAnimValue.RgbaColor && b is TypedAnimValue.RgbaColor -> true
    a is TypedAnimValue.SvgPathCommands && b is TypedAnimValue.SvgPathCommands ->
        a.commands.size == b.commands.size && a.commands.indices.all { i ->
            a.commands[i].verb == b.commands[i].verb && a.commands[i].args.size == b.commands[i].args.size
        }
    else -> false
}

private fun valueDistance(a: TypedAnimValue, b: TypedAnimValue): Double = when {
    a is TypedAnimValue.NumWithUnit && b is TypedAnimValue.NumWithUnit -> abs(b.value - a.value)
    a is TypedAnimValue.RgbaColor && b is TypedAnimValue.RgbaColor -> {
        val dr = b.r - a.r
        val dg = b.g - a.g
        val db = b.b - a.b
        kotlin.math.sqrt(dr * dr + dg * dg + db * db)
    }
    a is TypedAnimValue.NumList && b is TypedAnimValue.NumList && a.numbers.size == b.numbers.size -> {
        var sumSq = 0.0
        for (i in a.numbers.indices) {
            val d = b.numbers[i] - a.numbers[i]
            sumSq += d * d
        }
        kotlin.math.sqrt(sumSq)
    }
    else -> 1.0
}

private fun lerpTypedValue(a: TypedAnimValue, b: TypedAnimValue, t: Double): TypedAnimValue {
    if (!canInterpolate(a, b)) return if (t < 1.0) a else b
    return when (a) {
        is TypedAnimValue.NumWithUnit -> {
            b as TypedAnimValue.NumWithUnit
            val unit = a.unit.ifEmpty { b.unit }
            TypedAnimValue.NumWithUnit(a.value + (b.value - a.value) * t, unit)
        }
        is TypedAnimValue.NumList -> {
            b as TypedAnimValue.NumList
            val out = DoubleArray(a.numbers.size) { i -> a.numbers[i] + (b.numbers[i] - a.numbers[i]) * t }
            TypedAnimValue.NumList(out, a.commaSeparated)
        }
        is TypedAnimValue.RgbaColor -> {
            b as TypedAnimValue.RgbaColor
            TypedAnimValue.RgbaColor(
                r = a.r + (b.r - a.r) * t,
                g = a.g + (b.g - a.g) * t,
                b = a.b + (b.b - a.b) * t,
                a = a.a + (b.a - a.a) * t,
            )
        }
        is TypedAnimValue.SvgPathCommands -> {
            b as TypedAnimValue.SvgPathCommands
            val cmds = List(a.commands.size) { idx ->
                val ca = a.commands[idx]
                val cb = b.commands[idx]
                if (ca.verb == 'A' && ca.args.size == 7) {
                    val out = DoubleArray(7)
                    out[0] = ca.args[0] + (cb.args[0] - ca.args[0]) * t
                    out[1] = ca.args[1] + (cb.args[1] - ca.args[1]) * t
                    out[2] = ca.args[2] + (cb.args[2] - ca.args[2]) * t
                    out[3] = if (t < 0.5) ca.args[3] else cb.args[3]
                    out[4] = if (t < 0.5) ca.args[4] else cb.args[4]
                    out[5] = ca.args[5] + (cb.args[5] - ca.args[5]) * t
                    out[6] = ca.args[6] + (cb.args[6] - ca.args[6]) * t
                    PathCmd('A', out)
                } else {
                    PathCmd(ca.verb, DoubleArray(ca.args.size) { j -> ca.args[j] + (cb.args[j] - ca.args[j]) * t })
                }
            }
            TypedAnimValue.SvgPathCommands(cmds)
        }
        is TypedAnimValue.DiscreteString -> if (t < 1.0) a else b
    }
}

private fun addTypedValue(base: TypedAnimValue, delta: TypedAnimValue, scale: Double = 1.0): TypedAnimValue? = when {
    base is TypedAnimValue.NumWithUnit && delta is TypedAnimValue.NumWithUnit &&
        (smilUnitsCompatible(base.unit, delta.unit) || base.value == 0.0 || delta.value == 0.0) -> {
        val unit = base.unit.ifEmpty { delta.unit }
        TypedAnimValue.NumWithUnit(base.value + delta.value * scale, unit)
    }
    base is TypedAnimValue.NumList && delta is TypedAnimValue.NumList && base.numbers.size == delta.numbers.size -> {
        TypedAnimValue.NumList(DoubleArray(base.numbers.size) { i -> base.numbers[i] + delta.numbers[i] * scale }, base.commaSeparated)
    }
    base is TypedAnimValue.RgbaColor && delta is TypedAnimValue.RgbaColor -> {
        TypedAnimValue.RgbaColor(
            r = base.r + delta.r * scale,
            g = base.g + delta.g * scale,
            b = base.b + delta.b * scale,
            a = (base.a + delta.a * scale).coerceIn(0.0, 1.0),
        )
    }
    base is TypedAnimValue.SvgPathCommands && delta is TypedAnimValue.SvgPathCommands && canInterpolate(base, delta) -> {
        val cmds = List(base.commands.size) { idx ->
            val ca = base.commands[idx]
            val cb = delta.commands[idx]
            PathCmd(ca.verb, DoubleArray(ca.args.size) { j ->
                if (ca.verb == 'A' && (j == 3 || j == 4)) ca.args[j] else ca.args[j] + cb.args[j] * scale
            })
        }
        TypedAnimValue.SvgPathCommands(cmds)
    }
    else -> null
}

private fun formatTypedAnimValue(v: TypedAnimValue): String = when (v) {
    is TypedAnimValue.NumWithUnit -> "${formatSmilFloat(v.value)}${v.unit}"
    is TypedAnimValue.NumList -> {
        if (v.commaSeparated && v.numbers.size % 2 == 0) {
            buildString {
                for (i in v.numbers.indices step 2) {
                    if (i > 0) append(' ')
                    append(formatSmilFloat(v.numbers[i]))
                    append(',')
                    append(formatSmilFloat(v.numbers[i + 1]))
                }
            }
        } else {
            v.numbers.joinToString(" ") { formatSmilFloat(it) }
        }
    }
    is TypedAnimValue.RgbaColor -> {
        val r = v.r.roundToInt().coerceIn(0, 255)
        val g = v.g.roundToInt().coerceIn(0, 255)
        val b = v.b.roundToInt().coerceIn(0, 255)
        val a = v.a.coerceIn(0.0, 1.0)
        if (a >= 0.999) "rgb($r, $g, $b)" else "rgba($r, $g, $b, ${formatSmilFloat(a)})"
    }
    is TypedAnimValue.SvgPathCommands -> buildString {
        for ((idx, cmd) in v.commands.withIndex()) {
            if (idx > 0) append(' ')
            append(cmd.verb)
            for (j in cmd.args.indices) {
                append(' ')
                if (cmd.verb == 'A' && (j == 3 || j == 4)) {
                    append(if (cmd.args[j] >= 0.5) '1' else '0')
                } else {
                    append(formatSmilFloat(cmd.args[j]))
                }
            }
        }
    }
    is TypedAnimValue.DiscreteString -> v.text
}

private fun formatSmilFloat(value: Double): String {
    if (!value.isFinite()) return "0"
    val rounded = value.roundToLong()
    if (abs(value - rounded.toDouble()) < 1e-6 && abs(value) < 9e15) return rounded.toString()
    val f = value.toFloat()
    return if (f.isFinite()) f.toString() else "0"
}

private fun evaluateValueAnimation(
    state: ActiveSampleState,
    attrName: String,
    baseRaw: String,
): String? {
    val spec = state.spec
    val baseTyped = parseTypedAnimValue(baseRaw, attrName)

    val keyframes: List<TypedAnimValue>
    var implicitByAdditive = false
    var isToOnly = false

    if (spec.valuesList != null) {
        keyframes = spec.valuesList.map { parseTypedAnimValue(it, attrName) }
    } else if (spec.toValue != null) {
        val toTyped = parseTypedAnimValue(spec.toValue, attrName)
        if (spec.fromValue == null) isToOnly = true
        val fromTyped = spec.fromValue?.let { parseTypedAnimValue(it, attrName) } ?: baseTyped
        keyframes = listOf(fromTyped, toTyped)
    } else if (spec.byValue != null) {
        val byTyped = parseTypedAnimValue(spec.byValue, attrName)
        if (spec.fromValue != null) {
            val fromTyped = parseTypedAnimValue(spec.fromValue, attrName)
            val endTyped = addTypedValue(fromTyped, byTyped) ?: return null
            keyframes = listOf(fromTyped, endTyped)
        } else {
            // Pure `by` animation without `from`: SMIL 3.0 §12.6.2 defines it as additive from 0 -> by!
            val zeroTyped = zeroForTypedValue(byTyped) ?: return null
            keyframes = listOf(zeroTyped, byTyped)
            implicitByAdditive = true
        }
    } else {
        return null
    }

    if (keyframes.isEmpty()) return null
    val allInterpolable = keyframes.size > 1 && (0 until keyframes.lastIndex).all { canInterpolate(keyframes[it], keyframes[it + 1]) }
    val effectiveCalcMode = if (!allInterpolable) SmilCalcMode.Discrete else spec.calcMode

    val pacedFractions = if (effectiveCalcMode == SmilCalcMode.Paced && keyframes.size > 2) {
        computePacedFractions(keyframes.size) { i -> valueDistance(keyframes[i], keyframes[i + 1]) }
    } else null

    val prog = computeSegmentProgress(
        count = keyframes.size,
        calcMode = effectiveCalcMode,
        keyTimes = spec.keyTimes,
        keySplines = spec.keySplines,
        pacedFractions = pacedFractions,
        simpleProgress = state.simpleProgress,
        isFrozenAtEnd = state.isFrozenAtExactRepeatEnd,
    )

    var sampled = if (effectiveCalcMode == SmilCalcMode.Discrete || keyframes.size == 1) {
        keyframes[prog.segIndex]
    } else {
        lerpTypedValue(keyframes[prog.segIndex], keyframes[prog.segIndex + 1], prog.localT)
    }

    // SMIL 3.0 §12.6.2: `to`-only animations ignore both `accumulate` and `additive`.
    if (!isToOnly && spec.accumulateSum && state.repeatIteration > 0L) {
        addTypedValue(sampled, keyframes.last(), state.repeatIteration.toDouble())?.let { sampled = it }
    }

    if (!isToOnly && (spec.additiveSum || implicitByAdditive)) {
        addTypedValue(baseTyped, sampled)?.let { sampled = it }
    }

    return formatTypedAnimValue(sampled)
}

private fun zeroForTypedValue(v: TypedAnimValue): TypedAnimValue? = when (v) {
    is TypedAnimValue.NumWithUnit -> TypedAnimValue.NumWithUnit(0.0, v.unit)
    is TypedAnimValue.NumList -> TypedAnimValue.NumList(DoubleArray(v.numbers.size), v.commaSeparated)
    is TypedAnimValue.RgbaColor -> TypedAnimValue.RgbaColor(0.0, 0.0, 0.0, 0.0)
    else -> null
}

private inline fun computePacedFractions(count: Int, segmentDist: (Int) -> Double): List<Double>? {
    val segs = count - 1
    val cumulative = DoubleArray(count)
    for (i in 0 until segs) {
        val d = segmentDist(i)
        if (!d.isFinite() || d < 0.0) return null
        cumulative[i + 1] = cumulative[i] + d
    }
    val total = cumulative.last()
    if (total <= 0.0) return null
    return List(count) { i -> if (i == count - 1) 1.0 else cumulative[i] / total }
}

// --- Normalized SVG Path Command Parser for SMIL & CSS `d` morphing (SVG 2 §9.3.9) ---

internal fun parseNormalizedSvgPathCommands(data: String): List<PathCmd>? {
    val len = data.length
    var pos = 0

    fun isWs(c: Char): Boolean = c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\u000c'
    fun skipWs() {
        while (pos < len && isWs(data[pos])) pos++
    }
    fun skipCommaWs() {
        skipWs()
        if (pos < len && data[pos] == ',') {
            pos++
            skipWs()
        }
    }
    fun nextNum(allowLeadingComma: Boolean = true): Double? {
        if (allowLeadingComma) skipCommaWs() else skipWs()
        if (pos >= len) return null
        val start = pos
        if (data[pos] == '+' || data[pos] == '-') pos++
        val digitsStart = pos
        while (pos < len && data[pos] in '0'..'9') pos++
        val hadIntDigits = pos > digitsStart
        var hadFracDigits = false
        if (pos < len && data[pos] == '.') {
            pos++
            val fracStart = pos
            while (pos < len && data[pos] in '0'..'9') pos++
            hadFracDigits = pos > fracStart
        }
        if (!hadIntDigits && !hadFracDigits) {
            pos = start
            return null
        }
        if (pos < len && (data[pos] == 'e' || data[pos] == 'E')) {
            val expMark = pos
            pos++
            if (pos < len && (data[pos] == '+' || data[pos] == '-')) pos++
            val expDigitsStart = pos
            while (pos < len && data[pos] in '0'..'9') pos++
            if (pos == expDigitsStart) pos = expMark
        }
        return data.substring(start, pos).toDoubleOrNull()?.takeIf(Double::isFinite)
    }
    // SVG 2 §9.3.9: arc large-arc-flag and sweep-flag are single '0' or '1' bits and may be
    // concatenated without separators (e.g. `A 10 10 0 0120 0`).
    fun nextFlag(): Double? {
        skipCommaWs()
        if (pos >= len) return null
        return when (data[pos]) {
            '0' -> { pos++; 0.0 }
            '1' -> { pos++; 1.0 }
            else -> null
        }
    }

    skipWs()
    if (pos >= len) return null
    val firstChar = data[pos]
    if (firstChar != 'M' && firstChar != 'm') return null

    val result = ArrayList<PathCmd>()
    var cmd = ' '
    var curX = 0.0
    var curY = 0.0
    var startX = 0.0
    var startY = 0.0
    var prevCtrlX = 0.0
    var prevCtrlY = 0.0
    var prevOp = ' '

    while (true) {
        skipWs()
        if (pos >= len) break
        val ch = data[pos]
        val isCommandLetter = ch in "MmLlHhVvCcSsQqTtAaZz"
        val isExplicitCommand = if (isCommandLetter) {
            cmd = ch
            pos++
            true
        } else if (cmd == ' ' || ch.isLetter()) {
            return null
        } else {
            false
        }
        val firstArgComma = !isExplicitCommand
        val rel = cmd.isLowerCase()
        when (cmd.uppercaseChar()) {
            'M' -> {
                var x = nextNum(firstArgComma) ?: return null
                var y = nextNum(true) ?: return null
                if (rel) { x += curX; y += curY }
                curX = x; curY = y
                startX = x; startY = y
                result.add(PathCmd('M', doubleArrayOf(x, y)))
                cmd = if (rel) 'l' else 'L'
                prevOp = 'M'
            }
            'L' -> {
                var x = nextNum(firstArgComma) ?: return null
                var y = nextNum(true) ?: return null
                if (rel) { x += curX; y += curY }
                curX = x; curY = y
                result.add(PathCmd('L', doubleArrayOf(x, y)))
                prevOp = 'L'
            }
            'H' -> {
                var x = nextNum(firstArgComma) ?: return null
                if (rel) x += curX
                curX = x
                result.add(PathCmd('L', doubleArrayOf(curX, curY)))
                prevOp = 'L'
            }
            'V' -> {
                var y = nextNum(firstArgComma) ?: return null
                if (rel) y += curY
                curY = y
                result.add(PathCmd('L', doubleArrayOf(curX, curY)))
                prevOp = 'L'
            }
            'C' -> {
                var x1 = nextNum(firstArgComma) ?: return null
                var y1 = nextNum(true) ?: return null
                var x2 = nextNum(true) ?: return null
                var y2 = nextNum(true) ?: return null
                var x = nextNum(true) ?: return null
                var y = nextNum(true) ?: return null
                if (rel) { x1 += curX; y1 += curY; x2 += curX; y2 += curY; x += curX; y += curY }
                prevCtrlX = x2; prevCtrlY = y2
                curX = x; curY = y
                result.add(PathCmd('C', doubleArrayOf(x1, y1, x2, y2, x, y)))
                prevOp = 'C'
            }
            'S' -> {
                val x1 = if (prevOp == 'C') 2.0 * curX - prevCtrlX else curX
                val y1 = if (prevOp == 'C') 2.0 * curY - prevCtrlY else curY
                var x2 = nextNum(firstArgComma) ?: return null
                var y2 = nextNum(true) ?: return null
                var x = nextNum(true) ?: return null
                var y = nextNum(true) ?: return null
                if (rel) { x2 += curX; y2 += curY; x += curX; y += curY }
                prevCtrlX = x2; prevCtrlY = y2
                curX = x; curY = y
                result.add(PathCmd('C', doubleArrayOf(x1, y1, x2, y2, x, y)))
                prevOp = 'C'
            }
            'Q' -> {
                var qx = nextNum(firstArgComma) ?: return null
                var qy = nextNum(true) ?: return null
                var x = nextNum(true) ?: return null
                var y = nextNum(true) ?: return null
                if (rel) { qx += curX; qy += curY; x += curX; y += curY }
                prevCtrlX = qx; prevCtrlY = qy
                curX = x; curY = y
                result.add(PathCmd('Q', doubleArrayOf(qx, qy, x, y)))
                prevOp = 'Q'
            }
            'T' -> {
                val qx = if (prevOp == 'Q') 2.0 * curX - prevCtrlX else curX
                val qy = if (prevOp == 'Q') 2.0 * curY - prevCtrlY else curY
                var x = nextNum(firstArgComma) ?: return null
                var y = nextNum(true) ?: return null
                if (rel) { x += curX; y += curY }
                prevCtrlX = qx; prevCtrlY = qy
                curX = x; curY = y
                result.add(PathCmd('Q', doubleArrayOf(qx, qy, x, y)))
                prevOp = 'Q'
            }
            'A' -> {
                val rx = nextNum(firstArgComma) ?: return null
                val ry = nextNum(true) ?: return null
                val rot = nextNum(true) ?: return null
                val large = nextFlag() ?: return null
                val sweep = nextFlag() ?: return null
                var x = nextNum(true) ?: return null
                var y = nextNum(true) ?: return null
                if (rel) { x += curX; y += curY }
                curX = x; curY = y
                result.add(PathCmd('A', doubleArrayOf(rx, ry, rot, large, sweep, x, y)))
                prevOp = 'A'
            }
            'Z' -> {
                curX = startX; curY = startY
                result.add(PathCmd('Z', DoubleArray(0)))
                cmd = ' '
                prevOp = 'Z'
            }
            else -> return null
        }
        if (result.size > 4096) return null
    }
    return result.takeIf { it.isNotEmpty() }
}

// --- <animateTransform> Interpolation ---

private fun parseTransformArgs(raw: String, type: String): DoubleArray? {
    val nums = parseDoubleList(raw) ?: return null
    return when (type) {
        "translate" -> when (nums.size) {
            1 -> doubleArrayOf(nums[0], 0.0)
            2 -> nums
            else -> null
        }
        "scale" -> when (nums.size) {
            1 -> doubleArrayOf(nums[0], nums[0])
            2 -> nums
            else -> null
        }
        "rotate" -> when (nums.size) {
            1 -> doubleArrayOf(nums[0], 0.0, 0.0)
            3 -> nums
            else -> null
        }
        "skewx", "skewy" -> if (nums.size == 1) nums else null
        else -> null
    }
}

private fun identityTransformArgs(type: String): DoubleArray = when (type) {
    "scale" -> doubleArrayOf(1.0, 1.0)
    "translate" -> doubleArrayOf(0.0, 0.0)
    "rotate" -> doubleArrayOf(0.0, 0.0, 0.0)
    else -> doubleArrayOf(0.0)
}

private fun zeroDeltaTransformArgs(type: String): DoubleArray = when (type) {
    "scale", "translate" -> doubleArrayOf(0.0, 0.0)
    "rotate" -> doubleArrayOf(0.0, 0.0, 0.0)
    else -> doubleArrayOf(0.0)
}

private fun sampleTransformArgs(state: ActiveSampleState): DoubleArray? {
    val spec = state.spec
    val type = spec.transformType
    val keyframes: List<DoubleArray>
    if (spec.valuesList != null) {
        keyframes = spec.valuesList.map { parseTransformArgs(it, type) ?: return null }
    } else if (spec.toValue != null) {
        val toA = parseTransformArgs(spec.toValue, type) ?: return null
        val fromA = spec.fromValue?.let { parseTransformArgs(it, type) ?: return null } ?: identityTransformArgs(type)
        keyframes = listOf(fromA, toA)
    } else if (spec.byValue != null) {
        val byA = parseTransformArgs(spec.byValue, type) ?: return null
        if (spec.fromValue != null) {
            val fromA = parseTransformArgs(spec.fromValue, type) ?: return null
            keyframes = listOf(fromA, DoubleArray(fromA.size) { i -> fromA[i] + byA[i] })
        } else {
            // SVG 1.1 §19.2.15: pure `by` on animateTransform starts at zero-delta (0,0 even for scale!) and is implicitly additive.
            keyframes = listOf(zeroDeltaTransformArgs(type), byA)
        }
    } else {
        return null
    }

    val pacedFractions = if (spec.calcMode == SmilCalcMode.Paced && keyframes.size > 2) {
        computePacedFractions(keyframes.size) { i ->
            val a = keyframes[i]
            val b = keyframes[i + 1]
            when (type) {
                "translate", "scale" -> hypot(b[0] - a[0], b[1] - a[1])
                else -> abs(b[0] - a[0])
            }
        }
    } else null

    val prog = computeSegmentProgress(
        count = keyframes.size,
        calcMode = spec.calcMode,
        keyTimes = spec.keyTimes,
        keySplines = spec.keySplines,
        pacedFractions = pacedFractions,
        simpleProgress = state.simpleProgress,
        isFrozenAtEnd = state.isFrozenAtExactRepeatEnd,
    )

    val sampled = if (spec.calcMode == SmilCalcMode.Discrete || keyframes.size == 1) {
        keyframes[prog.segIndex].copyOf()
    } else {
        val a = keyframes[prog.segIndex]
        val b = keyframes[prog.segIndex + 1]
        DoubleArray(a.size) { j -> a[j] + (b[j] - a[j]) * prog.localT }
    }

    if (spec.accumulateSum && state.repeatIteration > 0) {
        val end = keyframes.last()
        for (j in sampled.indices) sampled[j] += end[j] * state.repeatIteration
    }
    return sampled
}

private fun evaluateAnimateTransformMatrix(state: ActiveSampleState): Matrix? {
    val args = sampleTransformArgs(state) ?: return null
    if (args.any { !it.toFloat().isFinite() }) return null
    val m = Matrix()
    when (state.spec.transformType) {
        "translate" -> m.setTranslate(args[0].toFloat(), args[1].toFloat())
        "scale" -> m.setScale(args[0].toFloat(), args[1].toFloat())
        "rotate" -> m.preRotate(args[0].toFloat(), args[1].toFloat(), args[2].toFloat())
        "skewx" -> {
            val t = kotlin.math.tan((args[0] % 180.0) * (kotlin.math.PI / 180.0)).toFloat()
            if (!t.isFinite()) return null
            m.preSkew(t, 0f)
        }
        "skewy" -> {
            val t = kotlin.math.tan((args[0] % 180.0) * (kotlin.math.PI / 180.0)).toFloat()
            if (!t.isFinite()) return null
            m.preSkew(0f, t)
        }
        else -> return null
    }
    return m
}

private fun evaluateAnimateTransformString(state: ActiveSampleState, currentBase: String?): String? {
    val spec = state.spec
    val args = sampleTransformArgs(state) ?: return null
    val fn = when (spec.transformType) {
        "translate" -> "translate(${formatSmilFloat(args[0])}, ${formatSmilFloat(args[1])})"
        "scale" -> "scale(${formatSmilFloat(args[0])}, ${formatSmilFloat(args[1])})"
        "rotate" -> "rotate(${formatSmilFloat(args[0])}, ${formatSmilFloat(args[1])}, ${formatSmilFloat(args[2])})"
        "skewx" -> "skewX(${formatSmilFloat(args[0])})"
        "skewy" -> "skewY(${formatSmilFloat(args[0])})"
        else -> return null
    }
    val implicitBy = spec.valuesList == null && spec.toValue == null && spec.fromValue == null && spec.byValue != null
    return if ((spec.additiveSum || implicitBy) && !currentBase.isNullOrBlank() && !currentBase.equals("none", true)) {
        "$currentBase $fn"
    } else fn
}

// --- <animateMotion> Evaluation ---

private fun evaluateAnimateMotion(
    state: ActiveSampleState,
    @Suppress("unused") viewport: SvgViewport,
    shapeResolver: (SvgNode) -> ResolvedMotionPath?,
): Matrix? {
    val spec = state.spec

    // Resolve motion path in priority order per SVG 1.1 §19.2.14: <mpath> > path > values > from/to/by
    var resolvedPath: ResolvedMotionPath? = null
    if (spec.mpathNode != null) {
        resolvedPath = shapeResolver(spec.mpathNode)
    }
    if (resolvedPath == null && spec.motionPathAttr != null) {
        val inline = try {
            svgInlineTextPath(spec.motionPathAttr)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (inline != null) {
            resolvedPath = ResolvedMotionPath(inline.path, inline.singleClosedSubpath, null)
        }
    }

    if (resolvedPath == null) {
        // Synthesize polyline Path from `values` or `from`/`to`/`by` coordinate pairs!
        val points = resolveMotionCoordinatePoints(spec) ?: return null
        if (points.isEmpty()) return null
        val path = Path()
        path.moveTo(points[0].first.toFloat(), points[0].second.toFloat())
        for (i in 1 until points.size) {
            path.lineTo(points[i].first.toFloat(), points[i].second.toFloat())
        }
        resolvedPath = ResolvedMotionPath(path, closedLoop = false, authorPathLength = null)

        // If `values`/`from`/`to` was used without `keyPoints`, segment progress is per coordinate pair unless calcMode="paced"!
        if (spec.keyPoints == null && spec.calcMode != SmilCalcMode.Paced && points.size > 1) {
            val prog = computeSegmentProgress(
                count = points.size,
                calcMode = spec.calcMode,
                keyTimes = spec.keyTimes,
                keySplines = spec.keySplines,
                pacedFractions = null,
                simpleProgress = state.simpleProgress,
                isFrozenAtEnd = state.isFrozenAtExactRepeatEnd,
            )
            val p0 = points[prog.segIndex]
            val p1 = if (spec.calcMode == SmilCalcMode.Discrete) p0 else points[minOf(prog.segIndex + 1, points.lastIndex)]
            var x = if (spec.calcMode == SmilCalcMode.Discrete) p0.first else p0.first + (p1.first - p0.first) * prog.localT
            var y = if (spec.calcMode == SmilCalcMode.Discrete) p0.second else p0.second + (p1.second - p0.second) * prog.localT
            if (spec.accumulateSum && state.repeatIteration > 0) {
                val endPt = points.last()
                x += endPt.first * state.repeatIteration
                y += endPt.second * state.repeatIteration
            }
            val dx = p1.first - p0.first
            val dy = p1.second - p0.second
            val tangent = if (dx != 0.0 || dy != 0.0) (kotlin.math.atan2(dy, dx) * (180.0 / kotlin.math.PI)).toFloat() else 0f
            return buildMotionMatrix(x.toFloat(), y.toFloat(), tangent, spec.motionRotateMode, spec.motionRotateAngle)
        }
    }

    val totalLength = resolvedPath.path.measuredLength()
    val kp = spec.keyPoints
    val fraction: Double = if (kp != null && kp.isNotEmpty()) {
        if (kp.size == 1) {
            kp[0]
        } else {
            val pacedFractions = if (spec.calcMode == SmilCalcMode.Paced && kp.size > 2) {
                computePacedFractions(kp.size) { i -> abs(kp[i + 1] - kp[i]) }
            } else null
            val prog = computeSegmentProgress(
                count = kp.size,
                calcMode = spec.calcMode,
                keyTimes = spec.keyTimes,
                keySplines = spec.keySplines,
                pacedFractions = pacedFractions,
                simpleProgress = state.simpleProgress,
                isFrozenAtEnd = state.isFrozenAtExactRepeatEnd,
            )
            if (spec.calcMode == SmilCalcMode.Discrete) kp[prog.segIndex]
            else kp[prog.segIndex] + (kp[prog.segIndex + 1] - kp[prog.segIndex]) * prog.localT
        }
    } else if (spec.keyTimes != null && spec.keyTimes.size >= 2 && spec.calcMode != SmilCalcMode.Paced) {
        val virtualCount = spec.keyTimes.size
        val segs = virtualCount - 1
        val prog = computeSegmentProgress(
            count = virtualCount,
            calcMode = spec.calcMode,
            keyTimes = spec.keyTimes,
            keySplines = spec.keySplines,
            pacedFractions = null,
            simpleProgress = state.simpleProgress,
            isFrozenAtEnd = state.isFrozenAtExactRepeatEnd,
        )
        if (spec.calcMode == SmilCalcMode.Discrete) prog.segIndex.toDouble() / segs
        else (prog.segIndex + prog.localT) / segs
    } else {
        if (spec.calcMode == SmilCalcMode.Discrete) {
            if (state.isFrozenAtExactRepeatEnd || state.simpleProgress >= 1.0) 1.0 else 0.0
        } else {
            state.simpleProgress
        }
    }

    // Note: for <animateMotion>, an open or closed path clamps distance to [0, totalLength] per iteration!
    val sample = resolvedPath.path.sampleAtDistance(fraction.coerceIn(0.0, 1.0) * totalLength, closedLoop = false) ?: return null
    var x = sample.x
    var y = sample.y
    if (spec.accumulateSum && state.repeatIteration > 0) {
        val endSample = resolvedPath.path.sampleAtDistance(totalLength, closedLoop = false)
        if (endSample != null) {
            x += endSample.x * state.repeatIteration
            y += endSample.y * state.repeatIteration
        }
    }
    return buildMotionMatrix(x, y, sample.tangentDegrees, spec.motionRotateMode, spec.motionRotateAngle)
}

private fun buildMotionMatrix(
    x: Float,
    y: Float,
    tangentDegrees: Float,
    mode: SmilMotionRotateMode,
    fixedAngle: Float,
): Matrix {
    val angle = when (mode) {
        SmilMotionRotateMode.Fixed -> fixedAngle
        SmilMotionRotateMode.Auto -> tangentDegrees
        SmilMotionRotateMode.AutoReverse -> tangentDegrees + 180f
    }
    return Matrix().apply {
        setTranslate(x, y)
        if (angle != 0f) preRotate(angle)
    }
}

private fun resolveMotionCoordinatePoints(spec: SmilAnimationSpec): List<Pair<Double, Double>>? {
    fun parsePair(raw: String): Pair<Double, Double>? {
        val nums = parseDoubleList(raw) ?: return null
        return when (nums.size) {
            1 -> nums[0] to 0.0
            2 -> nums[0] to nums[1]
            else -> null
        }
    }
    if (spec.valuesList != null) {
        return spec.valuesList.map { parsePair(it) ?: return null }
    }
    if (spec.toValue != null) {
        val toP = parsePair(spec.toValue) ?: return null
        val fromP = spec.fromValue?.let { parsePair(it) ?: return null } ?: (0.0 to 0.0)
        return listOf(fromP, toP)
    }
    if (spec.byValue != null) {
        val byP = parsePair(spec.byValue) ?: return null
        val fromP = spec.fromValue?.let { parsePair(it) ?: return null } ?: (0.0 to 0.0)
        return listOf(fromP, (fromP.first + byP.first) to (fromP.second + byP.second))
    }
    return null
}
