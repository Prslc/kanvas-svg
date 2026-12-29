package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Color
import io.github.yukonga.kanvassvg.graphics.Matrix
import io.github.yukonga.kanvassvg.graphics.Path
import io.github.yukonga.kanvassvg.graphics.RectF
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.ulp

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
private const val SMIL_PLAN_HORIZON = 86_400.0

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
    val valueTrack: SmilValueTrack?,
    val setValue: TypedAnimValue?,
) {
    val implicitBy = valuesList == null && toValue == null && fromValue == null && byValue != null
    val transformTrack = if (tag == "animateTransform") compileTransformTrack(this) else null
    val motionTrack = if (tag == "animateMotion") SmilMotionTrack(this) else null
}

internal class SmilEventTrigger(
    val targetId: String?,
    val targetNode: SvgNode?,
    val eventName: String,
    val timestampSeconds: Double,
)

internal class SmilDocumentPlan(
    val specs: List<SmilAnimationSpec>,
    val links: Map<SvgNode, NodeLinks>,
) {
    val isAnimated = specs.isNotEmpty()
    private val eventBegin = specs.any { spec -> spec.beginSpecs.any { it is SmilTimeSpec.Event } }
    val usesEvents = eventBegin || specs.any { spec -> spec.endSpecs.any { it is SmilTimeSpec.Event } }
    val timeline = SmilTimeline(specs)
    val hasMixedPacing = specs.any { it.valueTrack?.mixedPacing == true }
    // A lower paced track can have ended by the time a frozen `to` replays it.
    val pacedCoordinates: Map<SvgNode, Set<String>> = if (!hasMixedPacing) emptyMap() else {
        val attributes = HashMap<SvgNode, MutableSet<String>>()
        for (spec in specs) {
            if (spec.valueTrack?.mixedPacing != true) continue
            when (spec.target.name) {
                "linearGradient", "radialGradient", "pattern", "textPath" ->
                    attributes.getOrPut(spec.target, ::HashSet).add(requireNotNull(spec.attributeName))
            }
        }
        attributes
    }
    // Finish the parent cascade before any descendants read inherited or viewport-dependent values.
    val depth = if (links.isEmpty()) null else IntArray(specs.size) { i ->
        var count = 0
        var link = links[specs[i].target]
        while (link != null) {
            count++
            link = links[link.parent]
        }
        count
    }
    val durationMillis: Long?
        get() = when {
            !isAnimated -> 0L
            eventBegin || timeline.endSeconds >= SMIL_PLAN_HORIZON -> null
            else -> timeline.endMillis
        }
}

internal class SmilSampledValue(val text: String, val typed: TypedAnimValue?)

// A reference's user space belongs to the painted element. Text offsets additionally
// use the measured curve and the pathLength calibration of non-percentage lengths.
internal data class SmilCoordinates(
    val viewport: SvgViewport,
    val paintServer: SvgNode? = null,
    val pathLength: Float? = null,
    val pathScale: Double = 1.0,
    val fontSize: Float? = null,
)

internal class SmilNodeSample {
    val attributes = HashMap<String, SmilSampledValue>()
    var xml: MutableMap<String, String>? = null
        private set
    var css: MutableMap<String, String>? = null
        private set
    var scoped: ((SvgStyle, SmilCoordinates?, String?) -> SmilNodeSample)? = null
    var pacedCoordinates: Set<String>? = null
    private var dependencyPhase = -1
    private var dependencyStyle: SvgStyle? = null

    fun paintCoordinate(name: String, style: SvgStyle, viewport: SvgViewport): String? {
        if (pacedCoordinates?.contains(name) != true) return null
        return scoped?.invoke(style, SmilCoordinates(viewport, style.instanceHost), name)?.attributes?.get(name)?.text
    }

    // Resolve earlier phases through the target's actual cascade. Never include the
    // current sandwich in its own base, or repeatedly cascade unrelated attributes.
    fun cascadedBase(phase: Int, styles: SvgStyles, node: SvgNode, base: SvgStyle, millis: Double): SvgStyle {
        if (dependencyPhase == phase) return dependencyStyle ?: base
        var dependencies: SmilNodeSample? = null
        fun include(name: String) {
            if (name !in attributes) return
            val values = dependencies ?: SmilNodeSample().also { dependencies = it }
            xml?.get(name)?.let { values.record(name, it, SmilAttributeType.Xml) }
            css?.get(name)?.let { values.record(name, it, SmilAttributeType.Css) }
        }
        include("color-interpolation")
        if (phase > 1) {
            include("color")
            include("font-size")
        }
        dependencyPhase = phase
        dependencyStyle = dependencies?.let { styles.smilStyle(node, base.parent, base.useShadow, it, millis) }
        return dependencyStyle ?: base
    }

    fun record(attr: String, value: String, attrType: SmilAttributeType, typed: TypedAnimValue? = null) {
        attributes[attr] = SmilSampledValue(value, typed)
        val cssTarget = when (attrType) {
            SmilAttributeType.Xml -> false
            SmilAttributeType.Css -> true
            SmilAttributeType.Auto -> isCssAnimatableProperty(attr)
        }
        val destination = if (cssTarget) css ?: HashMap<String, String>().also { css = it }
            else xml ?: HashMap<String, String>().also { xml = it }
        destination[attr] = value
    }

    fun excluding(properties: Set<String>): SmilNodeSample {
        val result = SmilNodeSample()
        for ((name, value) in attributes) if (name !in properties) result.attributes[name] = value
        result.xml = xml?.filterTo(HashMap()) { it.key !in properties }?.takeIf { it.isNotEmpty() }
        result.css = css?.filterTo(HashMap()) { it.key !in properties }?.takeIf { it.isNotEmpty() }
        return result
    }
}

internal class SmilEvaluatedSample(
    private val nodes: Map<SvgNode, SmilNodeSample>,
    private val nodeSupplementalTransforms: Map<SvgNode, Matrix>,
    private val nodeMotionMatrices: Map<SvgNode, Matrix>,
) {
    val isEmpty: Boolean
        get() = nodes.isEmpty() && nodeSupplementalTransforms.isEmpty() && nodeMotionMatrices.isEmpty()

    fun sampleFor(node: SvgNode): SmilNodeSample? = nodes[node]
    fun xmlAttributesFor(node: SvgNode): Map<String, String>? = nodes[node]?.xml
    fun attribute(node: SvgNode, name: String): String? = nodes[node]?.attributes?.get(name)?.text
    fun getOrNode(node: SvgNode, name: String): String? = attribute(node, name) ?: node[name]

    // The cascade (including !important and CSS animations) may have replaced the SMIL result.
    fun pathCommands(node: SvgNode, data: String): List<PathCmd>? {
        val sampled = nodes[node]?.attributes?.get("d") ?: return null
        if (sampled.text != data) return null
        return (sampled.typed as? TypedAnimValue.SvgPathCommands)?.commands
    }

    fun pointCoordinates(node: SvgNode, data: String): DoubleArray? {
        val sampled = nodes[node]?.attributes?.get("points") ?: return null
        if (sampled.text != data) return null
        return (sampled.typed as? TypedAnimValue.NumList)?.numbers?.takeIf { it.size % 2 == 0 }
    }

    fun supplementalTransform(node: SvgNode): Matrix? = nodeSupplementalTransforms[node]
    fun motionMatrix(node: SvgNode): Matrix? = nodeMotionMatrices[node]

    companion object {
        val Empty = SmilEvaluatedSample(emptyMap(), emptyMap(), emptyMap())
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

private val emptySmilPlan = SmilDocumentPlan(emptyList(), emptyMap())

internal fun compileSmilDocumentPlan(document: SvgDocument, input: SvgInput): SmilDocumentPlan {
    val readme = input == SvgInput.Readme
    val specs = ArrayList<SmilAnimationSpec>()
    val compiler = SmilValueCompiler()

    fun walk(node: SvgNode, parent: SvgNode?) {
        if (!node.isXhtml && node.name in smilActiveAnimationElements) {
            if (specs.size < MAX_SMIL_ANIMATIONS) {
                parseSmilAnimationNode(specs.size, node, parent, document, readme, compiler)?.let(specs::add)
            }
            return
        }
        // Definitions can animate both referenced shapes and explicit href targets.
        for (child in node.children) {
            if (child.name != "#text") walk(child, node)
        }
    }
    walk(document.root, null)
    if (specs.isEmpty()) return emptySmilPlan

    val links = if (specs.any { it.valueTrack?.needsContext == true }) document.nodeIndex.links else emptyMap()
    return SmilDocumentPlan(specs, links)
}

private fun parseSmilAnimationNode(
    index: Int,
    node: SvgNode,
    parent: SvgNode?,
    document: SvgDocument,
    readme: Boolean,
    compiler: SmilValueCompiler,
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
        keyPoints = keyPoints,
        transformType = transformType,
        motionPathAttr = motionPathAttr,
        mpathNode = mpathNode,
        motionRotateMode = motionRotateMode,
        motionRotateAngle = motionRotateAngle,
        valueTrack = if ((tag == "animate" || tag == "animateColor") && attributeName != null) {
            compiler.compile(target, attributeName, valuesList, fromValue, toValue, byValue, additiveSum, calcMode)
        } else null,
        setValue = if (tag == "set" && attributeName != null && toValue != null) compiler.parse(toValue, attributeName.lowercase()) else null,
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

internal class SmilInterval(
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

/** Immutable after construction. Reuse must preserve both the lookahead cutoff and its work charge. */
internal class SmilTimeline(specs: List<SmilAnimationSpec>) {
    private var lower = Double.NEGATIVE_INFINITY
    private var upper = Double.POSITIVE_INFINITY
    var work = 0
        private set
    val intervals = resolveSmilIntervals(specs, SMIL_PLAN_HORIZON, emptyList(), this) { cost ->
        work += cost
        if (work > SVG_MAX_WORK * 4) {
            throw SvgLimitException(SvgFailureReason.ComplexityLimitExceeded, "SVG SMIL timeline resolution exceeds limits")
        }
    }
    val endSeconds = intervals.maxOfOrNull { list -> list.maxOfOrNull { it.end } ?: 0.0 }?.coerceAtLeast(0.0) ?: 0.0
    val endMillis = if (endSeconds.isFinite()) svgTimeCeilMillis(endSeconds) else null

    // Only second and subsequent starts are horizon-sensitive. A later start can even affect
    // an earlier sample via a negative syncbase offset, so do not extrapolate a truncated table.
    fun recordCutoff(begin: Double, excluded: Boolean) {
        if (excluded) upper = minOf(upper, begin) else lower = maxOf(lower, begin)
    }

    fun covers(horizon: Double): Boolean = horizon + 1e-9 >= lower && horizon + 1e-9 < upper
}

/** Returns when every SMIL interval has ended given [events], 0 when none started, or null when indefinite. */
internal fun smilActiveUntilMillis(plan: SmilDocumentPlan, events: List<SmilEventTrigger>): Long? {
    if (!plan.isAnimated) return 0L
    if (events.isEmpty()) return plan.timeline.endMillis
    val horizon = events.maxOf { it.timestampSeconds } + SMIL_PLAN_HORIZON
    var end = 0.0
    // Match the frame's initial charge before it resolves an event-dependent schedule.
    var remainingBudget = SVG_MAX_WORK - plan.specs.size
    for (intervals in resolveSmilIntervals(plan.specs, horizon, events) { work ->
        remainingBudget -= work
        require(remainingBudget >= 0) { "SVG SMIL timeline resolution exceeds limits" }
    }) {
        for (interval in intervals) {
            if (!interval.end.isFinite()) return null
            end = maxOf(end, interval.end)
        }
    }
    return svgTimeCeilMillis(end)
}

private fun resolveSmilIntervals(
    specs: List<SmilAnimationSpec>,
    horizonSeconds: Double,
    events: List<SmilEventTrigger>,
    timeline: SmilTimeline? = null,
    chargeWork: (Int) -> Unit,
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
            val next = buildIntervalsForSpec(spec, byId, current, horizonSeconds, events, timeline, chargeWork)
            if (next != current[spec.index]) {
                current[spec.index] = next
                changed = true
            }
        }
        if (!changed) break
    }
    return current
}

private fun smilBoundary(seconds: Double): Double {
    val millis = seconds * 1000.0
    val snapped = svgSnapInteger(millis)
    return if (snapped == millis) seconds else snapped / 1000.0
}

// Subtract on the clock grid so a delay does not move a later repeat just below its boundary.
private fun smilElapsed(end: Double, start: Double, simpleDur: Double): Double {
    val endMillis = end * 1000.0
    val startMillis = start * 1000.0
    if (!endMillis.isFinite() || !startMillis.isFinite()) return end - start
    val elapsed = (svgSnapInteger(endMillis) - svgSnapInteger(startMillis)) / 1000.0
    // Cancellation can cost many ULPs of elapsed time. Compare a candidate repeat
    // boundary on the absolute clock, not just the quotient after subtraction.
    val nearest = round(elapsed / simpleDur)
    if (nearest > 0.0 && nearest.isFinite()) {
        val repeated = nearest * simpleDur
        if (abs(start + repeated - end) <= start.ulp + end.ulp) return repeated
    }
    return elapsed
}

private fun buildIntervalsForSpec(
    spec: SmilAnimationSpec,
    byId: Map<String, SmilAnimationSpec>,
    resolved: Array<List<SmilInterval>>,
    horizonSeconds: Double,
    events: List<SmilEventTrigger>,
    timeline: SmilTimeline?,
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
        if (result.isNotEmpty()) {
            val excluded = b > horizonSeconds + 1e-9
            timeline?.recordCutoff(b, excluded)
            if (excluded) break
        }
        if (spec.restart == SmilRestartMode.Never && hasStartedOnce) break
        if (spec.restart == SmilRestartMode.WhenNotActive && b < previousIntervalEnd - 1e-12) continue

        // Keep IAD in duration space: adding a long begin delay only to subtract it
        // again can turn an exact repeat into the start of another iteration.
        var unextendedActiveDur = naturalRepeatActiveDur
        if (spec.endSpecs.isNotEmpty()) {
            while (endIdx < endTimes.size && endTimes[endIdx] < b) endIdx++
            val matchingEnd = if (endIdx < endTimes.size) endTimes[endIdx] else null
            if (matchingEnd == null) {
                if (!allowsOpenEnd) continue
            } else {
                unextendedActiveDur = minOf(unextendedActiveDur, smilElapsed(matchingEnd, b, simpleDur))
            }
        }
        if (unextendedActiveDur.isNaN()) continue
        var activeDur = unextendedActiveDur
        if (activeDur < spec.minSeconds) activeDur = spec.minSeconds
        if (spec.maxSeconds != null && activeDur > spec.maxSeconds) activeDur = spec.maxSeconds
        val activeEnd = if (activeDur.isFinite()) smilBoundary(b + activeDur) else Double.POSITIVE_INFINITY

        //Under restart="always", an earlier interval still active at `b` is cut short at `b`!
        if (spec.restart == SmilRestartMode.Always && result.isNotEmpty()) {
            val last = result.last()
            if (b >= last.begin && b < last.end) {
                val elapsed = smilElapsed(b, last.begin, last.simpleDur)
                result[result.lastIndex] = SmilInterval(last.begin, b, last.simpleDur, minOf(last.naturalActiveDur, elapsed))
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
        times.add(smilBoundary(t))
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
    val frozenAt: Double?,
)

private fun sampleState(spec: SmilAnimationSpec, intervals: List<SmilInterval>, time: Double): ActiveSampleState? {
    // Intervals are disjoint and half-open. A later start supersedes a frozen interval.
    val interval = intervals.lastOrNull { it.begin <= time } ?: return null
    if (time >= interval.end && spec.fill != SmilFillMode.Freeze) return null
    val begin = interval.begin
    // A min extension holds the natural end value (§5.4.3), not a new repeat.
    val end = minOf(interval.end, smilBoundary(begin + interval.naturalActiveDur))
    val held = time >= end
    val elapsed = if (held) interval.naturalActiveDur else smilElapsed(time, begin, interval.simpleDur).coerceAtLeast(0.0)
    val ratio = svgSnapInteger(elapsed / interval.simpleDur)
    val whole = floor(ratio)
    // SMIL 3 §5.4.5: freeze on the end of iteration k-1, not the start of k.
    val exactEnd = held && whole >= 1.0 && whole == ratio
    val iteration = if (exactEnd) whole - 1.0 else whole
    val progress = when {
        exactEnd -> 1.0
        !ratio.isFinite() -> 0.0
        else -> ratio - whole
    }
    val track = spec.valueTrack
    // At a complete repeat only the `to` value survives, unless it is itself contextual.
    val frozenAt = if (time > end && track?.kind == SmilValueKind.To && (!exactEnd || track.contextual)) end else null
    return ActiveSampleState(spec, begin, iteration.toLong(), progress, exactEnd, frozenAt)
}

private fun dependency(spec: SmilAnimationSpec) = when (spec.attributeName) {
    "color-interpolation", "font-size", "gradientUnits", "patternUnits", "maskUnits", "filterUnits" -> 0
    "color" -> 1
    else -> 2
}

private fun compareSmilPriority(a: ActiveSampleState, b: ActiveSampleState): Int {
    val phase = dependency(a.spec).compareTo(dependency(b.spec))
    if (phase != 0) return phase
    val cmp = a.activationTime.compareTo(b.activationTime)
    return if (cmp != 0) cmp else a.spec.index.compareTo(b.spec.index)
}

private typealias SmilReplay = (ActiveSampleState, SmilNodeSample, SvgStyle, SmilCoordinates?, Double) -> Unit

/** SMIL 3 §12.6.4: the result of a frozen `to` masks subsequent changes underneath it.
 * Reconstruct the sandwich at its exact endpoint even on a direct seek. Replaying a
 * coordinate can also read its referencing paint server's ordinary style; that lookup
 * drops the reference context. Other edges go to ancestors or earlier freezes. */
private class SmilHistory(
    private val plan: SmilDocumentPlan,
    private val intervals: Array<List<SmilInterval>>,
    private val styles: SvgStyles,
    private val chargeWork: (Int) -> Unit,
) {
    private data class Key(
        val node: SvgNode, val shadow: SvgUseShadow?, val time: Double, val until: SmilAnimationSpec?,
        val coordinates: SmilCoordinates? = null,
    )
    private class Snapshot(val style: SvgStyle, val values: SmilNodeSample?)

    private val specs = plan.specs.groupBy { it.target }
    private val snapshots = HashMap<Key, Snapshot>()
    private val byStyle = HashMap<SvgStyle, SmilNodeSample?>()
    private var depth = 0

    fun valuesFor(style: SvgStyle, current: SmilNodeSample?): SmilNodeSample? = if (style in byStyle) byStyle[style] else current

    fun frozen(state: ActiveSampleState, shadow: SvgUseShadow?, coordinates: SmilCoordinates?, replay: SmilReplay): SmilSampledValue? {
        val spec = state.spec
        // Layout supplied the live font size. Recompute it from the endpoint cascade
        // while retaining this instance's measured curve and length calibration.
        val scope = if (coordinates?.fontSize != null) coordinates.copy(fontSize = null) else coordinates
        val key = Key(spec.target, shadow, requireNotNull(state.frozenAt), spec, scope)
        return snapshot(key, replay).values?.attributes?.get(requireNotNull(spec.attributeName))
    }

    private fun snapshot(key: Key, replay: SmilReplay): Snapshot {
        chargeWork(1)
        snapshots[key]?.let { return it }
        require(depth < SVG_MAX_REFERENCE_DEPTH) { "SVG SMIL freeze dependencies exceed limits" }
        depth++
        return try {
            resolve(key, replay).also { snapshots[key] = it }
        } finally {
            depth--
        }
    }

    private fun resolve(key: Key, replay: SmilReplay): Snapshot {
        val (node, shadow, time, until, coordinates) = key
        val parent = plan.links[node]?.parent
        val parentKey = when {
            shadow != null && (node === shadow.root || shadow.childrenOnly && parent === shadow.root) ->
                shadow.host?.let { Key(it, shadow.outer, time, null) }
            else -> parent?.let { Key(it, shadow, time, null) }
        }
        val inherited = parentKey?.let { snapshot(it, replay).style }
        val millis = svgSnapInteger(time * 1000.0)
        val base = styles.smilStyle(node, inherited, shadow, null, millis)
        var states: MutableList<ActiveSampleState>? = null
        for (spec in specs[node].orEmpty()) {
            chargeWork(1)
            if (spec.tag != "set" && spec.valueTrack == null) continue
            if (until != null && spec.attributeName != until.attributeName && dependency(spec) >= dependency(until)) continue
            val times = intervals[spec.index]
            chargeWork(times.size)
            val state = sampleState(spec, times, time) ?: continue
            (states ?: ArrayList<ActiveSampleState>().also { states = it }).add(state)
        }
        val values = states?.let { stack ->
            stack.sortWith(::compareSmilPriority)
            val result = SmilNodeSample()
            val host = coordinates?.paintServer?.takeUnless { it === node }
            val hostStyle = host?.let { snapshot(Key(it, shadow, time, null), replay).style }
            for (state in stack) {
                chargeWork(2)
                val scope = if (state.spec.attributeName == until?.attributeName) coordinates else null
                replay(state, result, if (scope == null) base else hostStyle ?: base, scope, millis)
                if (state.spec === until) break
            }
            result
        }
        val style = if (values == null || until != null) base else styles.smilStyle(node, inherited, shadow, values, millis)
        byStyle[style] = values
        return Snapshot(style, values)
    }
}

/**
 * Evaluates all SMIL animations in [plan] at [sampleTimeMillis] (plus optional interactive [events]),
 * charging work against [chargeWork] and returning per-node animated attribute & transform overrides.
 */
internal fun evaluateSmilAnimations(
    plan: SmilDocumentPlan,
    sampleTimeMillis: Long,
    viewport: SvgViewport,
    events: List<SmilEventTrigger> = emptyList(),
    shapeResolver: (SvgNode) -> ResolvedMotionPath?,
    baseStyles: () -> SvgStyles,
    darkMode: Boolean,
    rootViewBox: RectF?,
    chargeWork: (Int) -> Unit,
): SmilEvaluatedSample {
    if (!plan.isAnimated || plan.specs.isEmpty()) return SmilEvaluatedSample.Empty
    val t = (sampleTimeMillis.coerceAtLeast(0L)).toDouble() / 1000.0
    chargeWork(plan.specs.size)

    val horizon = t + 1.0
    val timeline = if (events.isEmpty() || !plan.usesEvents) plan.timeline else null
    val intervalsBySpec = if (timeline != null && timeline.covers(horizon)) {
        chargeWork(timeline.work)
        timeline.intervals
    } else {
        resolveSmilIntervals(plan.specs, horizon, events, chargeWork = chargeWork)
    }

    val activeStates = ArrayList<ActiveSampleState>(plan.specs.size)
    for (spec in plan.specs) {
        sampleState(spec, intervalsBySpec[spec.index], t)?.let(activeStates::add)
    }
    if (activeStates.isEmpty()) return SmilEvaluatedSample.Empty

    // SMIL Sandwich Model: sort by (activationTime ASC, documentOrderIndex ASC) so later-activated or later-declared
    // animations sit higher in the sandwich (replacing or adding onto lower ones).
    val depth = plan.depth
    // Sandwich priority orders tracks of one attribute. Sample contextual dependencies
    // first, regardless of the relative document order of different attributes.
    activeStates.sortWith { a, b ->
        val level = if (depth == null) 0 else depth[a.spec.index].compareTo(depth[b.spec.index])
        if (level != 0) level else compareSmilPriority(a, b)
    }

    val nodes = HashMap<SvgNode, SmilNodeSample>()
    val transformOverrides = HashMap<SvgNode, Matrix>()
    val motionOverrides = HashMap<SvgNode, Matrix>()
    val frame = SmilFrameValues(chargeWork)
    val viewports = if (plan.hasMixedPacing) HashMap<SvgStyle, SvgViewport>() else null
    val history = if (activeStates.any { it.frozenAt != null }) {
        chargeWork(plan.specs.size)
        SmilHistory(plan, intervalsBySpec, baseStyles(), chargeWork)
    } else null
    val animatedInterpolation = activeStates.any { it.spec.attributeName == "color-interpolation" }
    val animatedDependencies = animatedInterpolation || activeStates.any {
        it.spec.attributeName == "color" || it.spec.attributeName == "font-size"
    }
    val needsCascade = history != null || animatedDependencies && activeStates.any {
        dependency(it.spec) > 0 && it.spec.valueTrack?.needsContext == true
    }
    val dependencyStyles = if (needsCascade) baseStyles() else null
    val millis = sampleTimeMillis.toDouble()
    val inherited = HashMap<SvgNode, SvgStyle>()
    val underlying = HashMap<SvgNode, SvgStyle>()
    fun resolveStyle(node: SvgNode, withAnimations: Boolean): SvgStyle {
        val sample = if (withAnimations) nodes[node] else null
        val cache = if (sample == null) underlying else inherited
        return cache.getOrPut(node) {
            chargeWork(1)
            val parent = plan.links[node]?.parent?.let { resolveStyle(it, withAnimations = true) }
            baseStyles().smilStyle(node, parent, null, sample)
        }
    }

    fun pacingViewport(node: SvgNode, style: SvgStyle): SvgViewport {
        val parentStyle = style.parent ?: return viewport
        val parent = if (style.useShadow?.root === node) parentStyle.instanceHost else plan.links[node]?.parent
        val cache = viewports ?: return viewport
        if (parent == null) return viewport
        cache[parentStyle]?.let { return it }
        chargeWork(1)
        val outer = pacingViewport(parent, parentStyle)
        val attrs = (if (history == null) nodes[parent] else history.valuesFor(parentStyle, nodes[parent]))?.attributes
        fun attr(name: String) = attrs?.get(name)?.text ?: parent[name]
        val root = parentStyle.parent == null
        val reference = if (root) outer.copy(rootFontSize = parentStyle.rootFontSize) else outer
        val inner = when (parent.name) {
            "svg", "symbol" -> {
                val box = (if (root) rootViewBox else null) ?: attr("viewBox")?.let { svgViewBox(it) }
                val hostStyle = if (parentStyle.useShadow?.root === parent) parentStyle.parent else null
                fun dimension(name: String, relative: Float): Float {
                    if (hostStyle != null) {
                        val host = hostStyle.instanceHost
                        val raw = host?.let {
                            val sample = if (history == null) nodes[it] else history.valuesFor(hostStyle, nodes[it])
                            sample?.attributes?.get(name)?.text ?: it[name]
                        }
                        val size = svgGeometrySize(raw, relative, Float.NaN, svgLength(hostStyle["font-size"], 16f, 16f), outer)
                        if (!size.isNaN()) return size
                    }
                    val raw = attrs?.get(name)?.text ?: if (root) parentStyle[name] else parent[name]
                    return svgGeometrySize(raw, relative, relative, svgLength(parentStyle["font-size"], 16f, 16f), outer)
                }
                reference.userCoordinates(box?.width() ?: dimension("width", outer.width), box?.height() ?: dimension("height", outer.height))
            }
            "pattern" -> {
                val box = attr("viewBox")?.let { svgViewBox(it) }
                when {
                    box != null -> reference.userCoordinates(box.width(), box.height())
                    attr("patternContentUnits") == "objectBoundingBox" -> reference.userCoordinates(1f, 1f)
                    else -> reference
                }
            }
            "clipPath", "mask", "filter" -> {
                val units = when (parent.name) {
                    "clipPath" -> "clipPathUnits"
                    "mask" -> "maskContentUnits"
                    else -> "primitiveUnits"
                }
                if (attr(units) == "objectBoundingBox") reference.userCoordinates(1f, 1f) else reference
            }
            else -> reference
        }
        cache[parentStyle] = inner
        return inner
    }

    fun sampleValue(state: ActiveSampleState, result: SmilNodeSample, base: SvgStyle?, coordinates: SmilCoordinates?, time: Double) {
        val spec = state.spec
        val attr = spec.attributeName ?: return
        // A textPath's actual curve only exists during layout. Defer its entire sandwich.
        if (coordinates == null && attr == "startOffset" && plan.pacedCoordinates[spec.target]?.contains(attr) == true) return
        if (spec.tag == "set") {
            result.record(attr, spec.toValue ?: return, spec.attributeType, spec.setValue)
            return
        }
        val track = spec.valueTrack ?: return
        if (state.frozenAt != null) {
            val frozen = requireNotNull(history).frozen(state, base?.useShadow, coordinates, ::sampleValue) ?: return
            result.record(attr, frozen.text, spec.attributeType, frozen.typed)
            return
        }
        if (track.resamplingWork > 0) chargeWork(track.resamplingWork)
        val phase = dependency(spec)
        val style = if (base != null && phase > 0 && dependencyStyles != null &&
            (coordinates?.paintServer == null || coordinates.paintServer === spec.target)
        ) result.cascadedBase(phase, dependencyStyles, spec.target, base, time) else base
        val reference = if (!track.mixedPacing) null else coordinates?.viewport ?: run {
            val outer = pacingViewport(spec.target, requireNotNull(style))
            val units = when (spec.target.name) {
                "linearGradient", "radialGradient" -> "gradientUnits"
                "pattern" -> "patternUnits"
                "mask" -> "maskUnits"
                "filter" -> "filterUnits"
                else -> null
            }
            if (units != null && (result.attributes[units]?.text ?: spec.target[units])?.trim() != "userSpaceOnUse") {
                outer.userCoordinates(1f, 1f)
            } else outer
        }
        val value = evaluateValueAnimation(state, track, result.attributes, style, darkMode, reference, coordinates, frame) ?: return
        result.record(attr, frame.format(value), spec.attributeType, value)
    }

    // Preserve the complete property sandwich, including lower <set> and fixed tracks. Only
    // those properties with a context-dependent track need to be replayed inside a shadow.
    val scoped = HashMap<SvgNode, MutableMap<String, MutableList<ActiveSampleState>>>()
    for (state in activeStates) {
        val spec = state.spec
        val attribute = spec.attributeName ?: continue
        if (spec.valueTrack?.needsContext != true &&
            !(attribute == "startOffset" && plan.pacedCoordinates[spec.target]?.contains(attribute) == true)
        ) continue
        val properties = scoped.getOrPut(spec.target, ::LinkedHashMap)
        if (attribute !in properties) properties[attribute] = ArrayList()
    }
    var idx = 0
    while (idx < activeStates.size) {
        val state = activeStates[idx++]
        val spec = state.spec
        chargeWork(2)
        when (spec.tag) {
            "animateMotion" -> {
                evaluateAnimateMotion(state, shapeResolver)?.let { motionMat ->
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
                    val currentBase = nodes[spec.target]?.attributes?.get(attr)?.text ?: spec.target[attr]
                    evaluateAnimateTransformString(state, currentBase)?.let { nextTransformStr ->
                        nodes.getOrPut(spec.target, ::SmilNodeSample).record(attr, nextTransformStr, SmilAttributeType.Xml)
                    }
                } else {
                    val implicitBy = spec.implicitBy
                    evaluateAnimateTransformMatrix(state)?.let { mat ->
                        val existing = transformOverrides[spec.target]
                        if (existing != null && (spec.additiveSum || implicitBy)) {
                            existing.preConcat(mat)
                        } else if (!spec.additiveSum && !implicitBy) {
                            // additive="replace" on <animateTransform> replaces the host's base XML & CSS `transform`!
                            nodes.getOrPut(spec.target, ::SmilNodeSample).record("transform", "none", SmilAttributeType.Css)
                            transformOverrides[spec.target] = mat
                        } else {
                            transformOverrides[spec.target] = mat
                        }
                    }
                }
            }
            "set", "animate", "animateColor" -> {
                val attr = spec.attributeName ?: continue
                scoped[spec.target]?.get(attr)?.add(state)
                val track = spec.valueTrack
                val style = if (track != null && (track.needsStyle(baseStyles) || animatedInterpolation && track.hasColors)) {
                    resolveStyle(spec.target, withAnimations = false)
                } else null
                sampleValue(state, nodes.getOrPut(spec.target, ::SmilNodeSample), style, null, millis)
            }
        }
    }

    for ((target, properties) in scoped) {
        val source = nodes.getValue(target)
        source.pacedCoordinates = plan.pacedCoordinates[target]
        source.scoped = { style, coordinates, property ->
            val result = if (property == null) {
                chargeWork(source.attributes.size)
                source.excluding(properties.keys)
            } else SmilNodeSample()
            fun replay(stack: List<ActiveSampleState>) {
                chargeWork(stack.size * 2)
                for (state in stack) sampleValue(state, result, style, coordinates, millis)
            }
            if (property == null) {
                for (stack in properties.values) replay(stack)
            } else properties[property]?.let { replay(it) }
            result
        }
    }
    return SmilEvaluatedSample(nodes, transformOverrides, motionOverrides)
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
    "x", "y", "cx", "cy", "r", "rx", "ry", "x1", "y1", "x2", "y2", "dx", "dy", "offset", "startOffset", "stroke-dashoffset" -> "0"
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
    pacedFractions: DoubleArray?,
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
    if (f >= 1.0) return SegmentProgress(segments - 1, 1.0)
    if (f <= 0.0) return SegmentProgress(0, 0.0)

    val paced = pacedFractions?.takeIf { calcMode == SmilCalcMode.Paced && it.size == count }
    val times = keyTimes?.takeIf { it.size == count && calcMode != SmilCalcMode.Paced }
    val seg: Int
    val rawLocal: Double
    if (paced == null && times == null) {
        val position = f * segments
        seg = position.toInt().coerceAtMost(segments - 1)
        rawLocal = position - seg
    } else {
        fun time(i: Int): Double = paced?.get(i) ?: requireNotNull(times)[i]
        var low = 0
        var high = segments
        while (low + 1 < high) {
            val mid = (low + high) / 2
            if (time(mid) <= f) low = mid else high = mid
        }
        seg = low
        val t0 = time(seg)
        val t1 = time(seg + 1)
        rawLocal = if (t1 <= t0) 1.0 else ((f - t0) / (t1 - t0)).coerceIn(0.0, 1.0)
    }
    val easedLocal = if (calcMode == SmilCalcMode.Spline && keySplines != null && seg < keySplines.size) {
        keySplines[seg].evaluate(rawLocal)
    } else {
        rawLocal
    }
    return SegmentProgress(seg, easedLocal)
}

// --- <animate> / <animateColor> Interpolation ---

internal sealed interface TypedAnimValue {
    sealed interface Quantity : TypedAnimValue {
        val isLength: Boolean
    }
    class NumWithUnit(val value: Double, val unit: String, override val isLength: Boolean) : Quantity
    class MixedLength(val terms: Map<String, Double>) : Quantity {
        override val isLength = true
    }
    class NumList(val numbers: DoubleArray, val commaSeparated: Boolean) : TypedAnimValue
    class RgbaColor(val r: Double, val g: Double, val b: Double, val a: Double) : TypedAnimValue {
        fun linear() = RgbaColor(svgSrgbToLinearChannel(r), svgSrgbToLinearChannel(g), svgSrgbToLinearChannel(b), a)
        fun srgb() = RgbaColor(svgLinearToSrgbChannel(r), svgLinearToSrgbChannel(g), svgLinearToSrgbChannel(b), a)
    }
    class SvgPathCommands(val commands: List<PathCmd>) : TypedAnimValue
    class DiscreteString(val text: String, val contextualColor: Boolean = false) : TypedAnimValue
}

internal class PathCmd(val verb: Char, val args: DoubleArray) {
    fun isArcFlag(index: Int) = verb == 'A' && (index == 3 || index == 4)
}

// SVG 2 #DProperty: implicit repetitions count as commands, but shorthand and
// its longhand are different types. Each verb has a fixed arity.
internal fun compatiblePathCommands(a: List<PathCmd>, b: List<PathCmd>): Boolean =
    a.size == b.size && a.indices.all { a[it].verb == b[it].verb }

private val numberUnitRegex = Regex("^([+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?)([a-zA-Z%]*)$")
private val numberListSeparator = Regex("[\\s,]+")
private val smilColorAttributes = setOf(
    "fill", "stroke", "color", "stop-color", "flood-color", "lighting-color", "solid-color", "viewport-fill", "background-color",
)
private val smilFractionAttributes = setOf(
    "opacity", "fill-opacity", "stroke-opacity", "stop-opacity", "flood-opacity", "solid-opacity", "viewport-fill-opacity", "offset",
)
private val smilHorizontalLengths = setOf("x", "cx", "rx", "x1", "x2", "dx", "fx", "width", "refx", "markerwidth", "textlength")
private val smilVerticalLengths = setOf("y", "cy", "ry", "y1", "y2", "dy", "fy", "height", "refy", "markerheight")
private val smilOtherLengths = setOf(
    "r", "fr", "stroke-width", "stroke-dashoffset", "stroke-dasharray", "font-size", "letter-spacing", "word-spacing", "baseline-shift", "startoffset",
)
private val smilListAttributes = setOf("viewbox", "stroke-dasharray", "stddeviation", "basefrequency", "dx", "dy", "rotate")

private fun colorValue(argb: Int) = TypedAnimValue.RgbaColor(
    Color.red(argb) / 255.0, Color.green(argb) / 255.0, Color.blue(argb) / 255.0, Color.alpha(argb) / 255.0,
)

private fun parseTypedAnimValue(raw: String, attr: String): TypedAnimValue {
    if (attr == "points") {
        val coordinates = parseAnimatedPointCoordinates(raw) ?: return TypedAnimValue.DiscreteString(raw)
        return TypedAnimValue.NumList(coordinates, commaSeparated = true)
    }
    val trimmed = raw.trim()
    if (attr == "d") {
        val path = parseNormalizedSvgPathCommands(trimmed)
        return if (path != null) TypedAnimValue.SvgPathCommands(path) else TypedAnimValue.DiscreteString(trimmed)
    }
    if (attr in smilColorAttributes || trimmed.startsWith('#') || trimmed.startsWith("rgb", true) || trimmed.startsWith("hsl", true)) {
        // currentColor and system colors must not capture the first renderer's theme or color.
        val color = svgColor(trimmed)
        if (!trimmed.startsWith('#') && (trimmed.contains("currentcolor", true) || svgColor(trimmed, darkMode = true) != color)) {
            return TypedAnimValue.DiscreteString(trimmed, contextualColor = true)
        }
        return if (color != null) colorValue(color) else TypedAnimValue.DiscreteString(trimmed)
    }
    numberUnitRegex.matchEntire(trimmed)?.let { match ->
        val num = match.groupValues[1].toDoubleOrNull()
        if (num != null && num.isFinite()) {
            val unit = match.groupValues[2].lowercase()
            if (unit == "%" && attr in smilFractionAttributes) return TypedAnimValue.NumWithUnit(num / 100.0, "", false)
            val length = (attr in smilHorizontalLengths || attr in smilVerticalLengths || attr in smilOtherLengths) &&
                resolveLength(1f, unit, 1f, 16f, geometryValidationViewport) != null
            return TypedAnimValue.NumWithUnit(num, unit, length)
        }
    }
    if (attr in smilListAttributes) {
        parseDoubleList(trimmed)?.let { return TypedAnimValue.NumList(it, commaSeparated = false) }
    }
    return TypedAnimValue.DiscreteString(trimmed)
}

private fun parseDoubleList(raw: String): DoubleArray? {
    val tokens = raw.trim { it == ',' || it.isWhitespace() }.split(numberListSeparator, limit = 2049)
    if (tokens.size > 2048) return null
    val numbers = DoubleArray(tokens.size)
    for (i in tokens.indices) numbers[i] = tokens[i].toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
    return numbers
}

private fun resolveColor(value: TypedAnimValue, currentColor: Int, darkMode: Boolean, linear: Boolean): TypedAnimValue {
    val color = when {
        value is TypedAnimValue.RgbaColor -> value
        value is TypedAnimValue.DiscreteString && value.contextualColor ->
            svgColor(value.text, currentColor, darkMode)?.let(::colorValue) ?: return value
        else -> return value
    }
    return if (linear) color.linear() else color
}

private fun smilUnitsCompatible(a: String, b: String): Boolean {
    if (a.equals(b, ignoreCase = true)) return true
    val aIsPx = a.isEmpty() || a.equals("px", ignoreCase = true)
    val bIsPx = b.isEmpty() || b.equals("px", ignoreCase = true)
    return aIsPx && bIsPx
}

private fun canInterpolate(a: TypedAnimValue, b: TypedAnimValue): Boolean = when {
    a is TypedAnimValue.Quantity && b is TypedAnimValue.Quantity ->
        a.isLength && b.isLength || a is TypedAnimValue.NumWithUnit && b is TypedAnimValue.NumWithUnit &&
            (smilUnitsCompatible(a.unit, b.unit) || a.value == 0.0 || b.value == 0.0)
    a is TypedAnimValue.NumList && b is TypedAnimValue.NumList -> a.numbers.size == b.numbers.size
    a is TypedAnimValue.RgbaColor && b is TypedAnimValue.RgbaColor -> true
    a is TypedAnimValue.SvgPathCommands && b is TypedAnimValue.SvgPathCommands ->
        compatiblePathCommands(a.commands, b.commands)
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

// Defer length-percentage resolution to the geometry consumer. In particular, a <use>
// instance and a nested <svg> may have entirely different percentage bases. Combining
// like units keeps a stack of additive animations bounded by the supported length units.
private fun combineQuantities(
    a: TypedAnimValue.Quantity, b: TypedAnimValue.Quantity, left: Double, right: Double,
): TypedAnimValue.Quantity {
    if (a is TypedAnimValue.NumWithUnit && b is TypedAnimValue.NumWithUnit &&
        (smilUnitsCompatible(a.unit, b.unit) || a.value == 0.0 || b.value == 0.0)
    ) {
        val unit = when {
            a.value == 0.0 -> b.unit
            b.value == 0.0 -> a.unit
            else -> a.unit.ifEmpty { b.unit }
        }
        return TypedAnimValue.NumWithUnit(a.value * left + b.value * right, unit, a.isLength && b.isLength)
    }
    val terms = linkedMapOf<String, Double>()
    fun add(unit: String, value: Double) {
        val key = unit.ifEmpty { "px" }
        terms[key] = (terms[key] ?: 0.0) + value
    }
    fun collect(value: TypedAnimValue.Quantity, weight: Double) {
        when (value) {
            is TypedAnimValue.NumWithUnit -> add(value.unit, value.value * weight)
            is TypedAnimValue.MixedLength -> for ((unit, amount) in value.terms) add(unit, amount * weight)
        }
    }
    collect(a, left)
    collect(b, right)
    return TypedAnimValue.MixedLength(terms)
}

private fun lerpTypedValue(a: TypedAnimValue, b: TypedAnimValue, t: Double): TypedAnimValue {
    if (t <= 0.0) return a
    if (t >= 1.0) return b
    return when (a) {
        is TypedAnimValue.Quantity -> combineQuantities(a, b as TypedAnimValue.Quantity, 1.0 - t, t)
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
                PathCmd(ca.verb, DoubleArray(ca.args.size) { j -> ca.args[j] + (cb.args[j] - ca.args[j]) * t })
            }
            TypedAnimValue.SvgPathCommands(cmds)
        }
        is TypedAnimValue.DiscreteString -> if (t < 1.0) a else b
    }
}

private fun addTypedValue(base: TypedAnimValue, delta: TypedAnimValue, scale: Double = 1.0): TypedAnimValue? = when {
    base is TypedAnimValue.Quantity && delta is TypedAnimValue.Quantity && canInterpolate(base, delta) ->
        combineQuantities(base, delta, 1.0, scale)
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
            PathCmd(ca.verb, DoubleArray(ca.args.size) { j -> ca.args[j] + cb.args[j] * scale })
        }
        TypedAnimValue.SvgPathCommands(cmds)
    }
    else -> null
}

private fun formatTypedAnimValue(v: TypedAnimValue): String = when (v) {
    is TypedAnimValue.NumWithUnit -> "${formatSmilFloat(v.value)}${v.unit}"
    is TypedAnimValue.MixedLength -> v.terms.entries.joinToString(" + ", "calc(", ")") { (unit, value) -> "${formatSmilFloat(value)}$unit" }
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
        val r = (v.r * 255.0).roundToInt().coerceIn(0, 255)
        val g = (v.g * 255.0).roundToInt().coerceIn(0, 255)
        val b = (v.b * 255.0).roundToInt().coerceIn(0, 255)
        val a = v.a.coerceIn(0.0, 1.0)
        if (a >= 0.999) "rgb($r, $g, $b)" else "rgba($r, $g, $b, ${formatSmilFloat(a)})"
    }
    is TypedAnimValue.SvgPathCommands -> buildString {
        for ((idx, cmd) in v.commands.withIndex()) {
            if (idx > 0) append(' ')
            append(cmd.verb)
            for (j in cmd.args.indices) {
                append(' ')
                if (cmd.isArcFlag(j)) {
                    append(if (cmd.args[j] != 0.0) '1' else '0')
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

private fun expandedValueWork(value: TypedAnimValue): Int = when (value) {
    is TypedAnimValue.SvgPathCommands -> (value.commands.size + 3) / 4
    is TypedAnimValue.NumList -> (value.numbers.size + 15) / 16
    else -> 0
}

/** The base is shared by all tracks on a target, not copied once per `to` animation. */
private class SmilValueCompiler {
    private val bases = HashMap<SvgNode, MutableMap<String, SmilSampledValue>>()
    private var remaining = SVG_MAX_WORK * 4

    fun parse(text: String, attr: String): TypedAnimValue {
        val value = parseTypedAnimValue(text, attr)
        // Bound expansion of compact command streams and long lists across the whole plan,
        // in addition to the per-value limits in the parsers and the per-frame work budget.
        remaining -= expandedValueWork(value)
        if (remaining < 0) {
            throw SvgLimitException(SvgFailureReason.ComplexityLimitExceeded, "SVG SMIL keyframe data exceeds limits")
        }
        return value
    }

    fun compile(
        target: SvgNode, attribute: String, values: List<String>?, from: String?, to: String?, by: String?,
        additive: Boolean, mode: SmilCalcMode,
    ): SmilValueTrack {
        val attr = attribute.lowercase()
        val kind = when {
            values != null -> SmilValueKind.Values
            to != null && from == null -> SmilValueKind.To
            to != null -> SmilValueKind.Values
            from == null -> SmilValueKind.By
            else -> SmilValueKind.FromBy
        }
        val source = if (values != null) {
            values.map { parse(it, attr) }
        } else {
            val last = parse(to ?: requireNotNull(by), attr)
            if (from == null) listOf(last) else listOf(parse(from, attr), last)
        }
        val base = if (additive || kind == SmilValueKind.By || kind == SmilValueKind.To) {
            bases.getOrPut(target, ::HashMap).getOrPut(attribute) {
                val text = target[attribute] ?: extractInlineStyleProperty(target["style"], attribute)
                    ?: defaultSmilBaseAttributeValue(target, attribute)
                SmilSampledValue(text, parse(text, attr))
            }
        } else null
        return SmilValueTrack(attr, kind, source, base, mode)
    }
}

/** Computed CSS values can be shared across many targets. Neither they nor their expanded
 * geometry may escape this frame (or evade its work budget on a cache hit). */
private class SmilFrameValues(private val chargeWork: (Int) -> Unit) {
    private var parsed: MutableMap<String, MutableMap<String, TypedAnimValue>>? = null
    private var formatted: MutableMap<TypedAnimValue, String>? = null

    fun chargeText(text: String?) {
        if (text != null && text.length >= 128) chargeWork(text.length / 128)
    }

    fun parse(text: String, attr: String): TypedAnimValue {
        chargeText(text)
        if (attr != "d" && attr !in smilListAttributes && text.length < 128) return parseTypedAnimValue(text, attr)
        val cache = parsed ?: HashMap<String, MutableMap<String, TypedAnimValue>>().also { parsed = it }
        return cache.getOrPut(attr, ::HashMap).getOrPut(text) {
            parseTypedAnimValue(text, attr).also(::chargeExpansion)
        }
    }

    fun chargeExpansion(value: TypedAnimValue) {
        val work = expandedValueWork(value)
        if (work != 0) chargeWork(work)
    }

    fun format(value: TypedAnimValue): String {
        if (value is TypedAnimValue.DiscreteString) chargeText(value.text)
        if (value !is TypedAnimValue.SvgPathCommands && value !is TypedAnimValue.NumList) return formatTypedAnimValue(value)
        chargeExpansion(value)
        val cache = formatted ?: HashMap<TypedAnimValue, String>().also { formatted = it }
        return cache.getOrPut(value) { formatTypedAnimValue(value) }
    }
}

internal enum class SmilValueKind { Values, To, By, FromBy }

internal class SmilValueFrames(
    val values: List<TypedAnimValue>,
    val mode: SmilCalcMode,
    val paced: DoubleArray?,
)

private fun isContextualColor(value: TypedAnimValue?): Boolean = value is TypedAnimValue.DiscreteString && value.contextualColor

internal class SmilValueTrack(
    val attr: String,
    val kind: SmilValueKind,
    private val source: List<TypedAnimValue>,
    val base: SmilSampledValue?,
    private val mode: SmilCalcMode,
) {
    val contextual = source.any(::isContextualColor)
    val hasColors = contextual || source.any { it is TypedAnimValue.RgbaColor }
    val mixedPacing = mode == SmilCalcMode.Paced && source.size > 2 && hasMixedLengths()
    val needsContext = base != null || hasColors || mixedPacing
    // Contextual expressions are parsed again against each instance's currentColor.
    // Charge their original text, not just the short RGBA result that gets serialized.
    val resamplingWork = when {
        contextual -> source.size / 16 + source.sumOf { value ->
            if (value is TypedAnimValue.DiscreteString && value.contextualColor) value.text.length / 128 else 0
        }
        mixedPacing -> source.size / 16
        else -> 0
    }

    fun needsStyle(styles: () -> SvgStyles): Boolean = base != null || mixedPacing || contextual ||
        hasColors && (styles().hasColorInterpolationDeclarations || styles().hasCssAnimations)

    private val fixed = !contextual && (kind != SmilValueKind.To || !isContextualColor(base?.typed))
    private val compiled = if (fixed) prepare(source, base?.typed) else null
    private val linearCompiled by lazy {
        val from = if (kind == SmilValueKind.To) base?.typed?.let { resolveColor(it, Color.BLACK, false, true) } else null
        prepare(source.map { resolveColor(it, Color.BLACK, false, true) }, from)
    }

    private fun hasMixedLengths(): Boolean {
        val first = source.first() as? TypedAnimValue.NumWithUnit ?: return false
        var mixed = false
        for (value in source) {
            if (value !is TypedAnimValue.NumWithUnit || !value.isLength) return false
            if (!smilUnitsCompatible(first.unit, value.unit)) mixed = true
        }
        return mixed
    }

    fun frames(underlying: TypedAnimValue?, currentColor: Int, darkMode: Boolean, linear: Boolean): SmilValueFrames? {
        if (fixed && (kind != SmilValueKind.To || underlying === base?.typed)) {
            return if (linear) linearCompiled else compiled
        }
        val values = if (contextual || linear) source.map { resolveColor(it, currentColor, darkMode, linear) } else source
        val from = if (kind == SmilValueKind.To && underlying != null) resolveColor(underlying, currentColor, darkMode, linear) else null
        return prepare(values, from)
    }

    private fun prepare(values: List<TypedAnimValue>, underlying: TypedAnimValue?): SmilValueFrames? {
        val frames = when (kind) {
            SmilValueKind.Values -> values
            SmilValueKind.To -> listOf(underlying ?: return null, values.single())
            SmilValueKind.By -> listOf(zeroForTypedValue(values.single()) ?: return null, values.single())
            SmilValueKind.FromBy -> listOf(values.first(), addTypedValue(values.first(), values.last()) ?: return null)
        }
        // SVG 2 §9.3.9: path addition requires the same structure throughout, even
        // when calcMode is discrete or the current frame happens to match the base.
        val additivePath = attr == "d" && base != null && kind != SmilValueKind.To
        val compatible = (mode != SmilCalcMode.Discrete || additivePath) &&
            (0 until frames.lastIndex).all { canInterpolate(frames[it], frames[it + 1]) }
        if (additivePath && !compatible) return null
        val interpolate = mode != SmilCalcMode.Discrete && frames.size > 1 && compatible
        val effective = if (interpolate) mode else SmilCalcMode.Discrete
        val paced = if (effective == SmilCalcMode.Paced && frames.size > 2 && !mixedPacing && frames.first() !is TypedAnimValue.SvgPathCommands) {
            computePacedFractions(frames.size) { i -> valueDistance(frames[i], frames[i + 1]) }
        } else null
        return SmilValueFrames(frames, effective, paced)
    }
}

private fun mixedLengthPacing(
    frames: List<TypedAnimValue>, attr: String, viewport: SvgViewport, style: SvgStyle, fontSize: Float, coordinates: SmilCoordinates?,
): DoubleArray? {
    // SVG 2 §8.9: horizontal and vertical percentages use their respective axes;
    // other geometric lengths (notably r and stroke-width) use the normalized diagonal.
    val relative = when (attr) {
        in smilHorizontalLengths -> viewport.width
        in smilVerticalLengths -> viewport.height
        "font-size" -> fontSize
        "baseline-shift" -> style.textLineAdvance(fontSize)
        "startoffset" -> coordinates?.pathLength ?: return null
        else -> viewport.diagonal
    }
    fun position(index: Int): Double {
        val value = frames[index] as TypedAnimValue.NumWithUnit
        val length = resolveLength(value.value.toFloat(), value.unit, relative, fontSize, viewport)?.toDouble() ?: return Double.NaN
        return if (coordinates?.pathLength != null && length != 0.0 && value.unit != "%") length * coordinates.pathScale else length
    }
    var previous = position(0)
    return computePacedFractions(frames.size) { i ->
        val next = position(i + 1)
        val distance = abs(next - previous)
        previous = next
        distance
    }
}

private fun evaluateValueAnimation(
    state: ActiveSampleState,
    track: SmilValueTrack,
    overrides: Map<String, SmilSampledValue>,
    style: SvgStyle?,
    darkMode: Boolean,
    pacingViewport: SvgViewport?,
    coordinates: SmilCoordinates?,
    frame: SmilFrameValues,
): TypedAnimValue? {
    val spec = state.spec
    val attr = track.attr
    val previous = spec.attributeName?.let { overrides[it] }
    val cssBase = track.base != null && previous == null && spec.attributeType != SmilAttributeType.Xml && isCssAnimatableProperty(attr)
    val underlying = track.base?.let { base ->
        val declared = if (cssBase && style?.hasDeclared(attr) == true) style[attr] else null
        when {
            previous != null -> previous.typed ?: frame.parse(previous.text, attr)
            declared != null && declared != base.text -> frame.parse(declared, attr)
            else -> base.typed
        }
    }
    if (underlying is TypedAnimValue.DiscreteString && underlying.contextualColor) frame.chargeText(underlying.text)
    val currentColor = if (track.contextual || isContextualColor(underlying)) {
        val color = style?.get("color")
        frame.chargeText(color)
        svgColor(color, darkMode = darkMode) ?: Color.BLACK
    } else Color.BLACK
    // SVG 2 §13.9 uses the animated element's cascaded property, not the animation's.
    val linear = track.hasColors && style?.isLinearColorInterpolation == true
    val compiled = track.frames(underlying, currentColor, darkMode, linear) ?: return null
    val keyframes = compiled.values
    val paced = if (pacingViewport != null) {
        // CSS 2 §15.7: percentages and font-relative lengths on font-size itself
        // refer to the parent, not to the target's unanimated font-size.
        val targetStyle = requireNotNull(style)
        val parentSize = svgLength(targetStyle.parent?.get("font-size"), 16f, 16f)
        val fontSize = if (attr == "font-size") parentSize else coordinates?.fontSize
            ?: svgLength(targetStyle["font-size"], parentSize, parentSize, parentSize, pacingViewport)
        mixedLengthPacing(keyframes, attr, pacingViewport, targetStyle, fontSize, coordinates)
    } else compiled.paced
    val prog = computeSegmentProgress(
        keyframes.size, compiled.mode, spec.keyTimes, spec.keySplines, paced,
        state.simpleProgress, state.isFrozenAtExactRepeatEnd,
    )
    val a = keyframes[prog.segIndex]
    var sampled = if (compiled.mode == SmilCalcMode.Discrete) a else {
        if (prog.localT > 0.0 && prog.localT < 1.0) frame.chargeExpansion(a)
        lerpTypedValue(a, keyframes[prog.segIndex + 1], prog.localT)
    }

    // SMIL 3.0 §12.6.2: `to` uses the current sandwich result and ignores additive and accumulate.
    if (track.kind != SmilValueKind.To) {
        if (spec.accumulateSum && state.repeatIteration > 0L) {
            frame.chargeExpansion(sampled)
            sampled = addTypedValue(sampled, keyframes.last(), state.repeatIteration.toDouble()) ?: sampled
        }
        if (underlying != null) {
            val base = resolveColor(underlying, currentColor, darkMode, linear)
            frame.chargeExpansion(base)
            sampled = addTypedValue(base, sampled) ?: if (attr == "d") return null else sampled
        }
    }
    return if (linear && sampled is TypedAnimValue.RgbaColor) sampled.srgb() else sampled
}

private fun zeroForTypedValue(v: TypedAnimValue): TypedAnimValue? = when (v) {
    is TypedAnimValue.NumWithUnit -> TypedAnimValue.NumWithUnit(0.0, v.unit, v.isLength)
    is TypedAnimValue.NumList -> TypedAnimValue.NumList(DoubleArray(v.numbers.size), v.commaSeparated)
    is TypedAnimValue.SvgPathCommands -> TypedAnimValue.SvgPathCommands(v.commands.map { PathCmd(it.verb, DoubleArray(it.args.size)) })
    is TypedAnimValue.RgbaColor -> TypedAnimValue.RgbaColor(0.0, 0.0, 0.0, 0.0)
    else -> null
}

private inline fun computePacedFractions(count: Int, segmentDist: (Int) -> Double): DoubleArray? {
    val segs = count - 1
    val cumulative = DoubleArray(count)
    for (i in 0 until segs) {
        val d = segmentDist(i)
        if (!d.isFinite() || d < 0.0) return null
        cumulative[i + 1] = cumulative[i] + d
    }
    val total = cumulative.last()
    if (total <= 0.0 || !total.isFinite()) return null
    for (i in 1 until count) cumulative[i] /= total
    return cumulative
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
        return parseFastDouble(data, start, pos).takeIf(Double::isFinite)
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
        if (result.size == 4096) return null
        val relative = cmd.isLowerCase()
        val verb = cmd.uppercaseChar()
        val arity = when (verb) {
            'Z' -> 0
            'H', 'V' -> 1
            'M', 'L', 'T' -> 2
            'Q', 'S' -> 4
            'C' -> 6
            'A' -> 7
            else -> return null
        }
        val command = PathCmd(verb, DoubleArray(arity))
        val args = command.args
        for (i in args.indices) {
            args[i] = if (command.isArcFlag(i)) nextFlag() ?: return null
            else nextNum(i != 0 || !isExplicitCommand) ?: return null
        }
        // Convert relative coordinates to absolute, without expanding H/V/S/T.
        // Reflect smooth controls only after interpolation, at geometry replay.
        when (verb) {
            'Z' -> {
                curX = startX
                curY = startY
                cmd = ' '
            }
            'H' -> {
                if (relative) args[0] += curX
                curX = args[0]
            }
            'V' -> {
                if (relative) args[0] += curY
                curY = args[0]
            }
            else -> {
                if (relative) {
                    val firstCoordinate = if (verb == 'A') 5 else 0
                    for (i in firstCoordinate until arity step 2) {
                        args[i] += curX
                        args[i + 1] += curY
                    }
                }
                curX = args[arity - 2]
                curY = args[arity - 1]
                if (verb == 'M') {
                    startX = curX
                    startY = curY
                    cmd = if (relative) 'l' else 'L'
                }
            }
        }
        result.add(command)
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

internal class SmilTransformTrack(val values: List<DoubleArray>, val pacedFractions: DoubleArray?)

private fun compileTransformTrack(spec: SmilAnimationSpec): SmilTransformTrack? {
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
    return SmilTransformTrack(keyframes, pacedFractions)
}

private fun sampleTransformArgs(state: ActiveSampleState): DoubleArray? {
    val spec = state.spec
    val track = spec.transformTrack ?: return null
    val keyframes = track.values
    val prog = computeSegmentProgress(
        count = keyframes.size,
        calcMode = spec.calcMode,
        keyTimes = spec.keyTimes,
        keySplines = spec.keySplines,
        pacedFractions = track.pacedFractions,
        simpleProgress = state.simpleProgress,
        isFrozenAtEnd = state.isFrozenAtExactRepeatEnd,
    )

    val sampled = if (spec.calcMode == SmilCalcMode.Discrete || keyframes.size == 1) {
        val frame = keyframes[prog.segIndex]
        if (spec.accumulateSum && state.repeatIteration > 0) frame.copyOf() else frame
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
    return if ((spec.additiveSum || spec.implicitBy) && !currentBase.isNullOrBlank() && !currentBase.equals("none", true)) {
        "$currentBase $fn"
    } else fn
}

// --- <animateMotion> Evaluation ---

internal class SmilMotionTrack(spec: SmilAnimationSpec) {
    val points = resolveMotionCoordinatePoints(spec)
    val pacedFractions = spec.keyPoints?.takeIf { spec.calcMode == SmilCalcMode.Paced && it.size > 2 }?.let { kp ->
        computePacedFractions(kp.size) { i -> abs(kp[i + 1] - kp[i]) }
    }

    // An mpath can depend on the current renderer. Its fallback is static and need not be
    // constructed unless used. Measuring finalizes the path before concurrent read-only sampling.
    val fallback by lazy {
        val inline = spec.motionPathAttr?.let {
            try {
                svgInlineTextPath(it)?.path
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val path = inline ?: points?.takeUnless {
            spec.keyPoints == null && spec.calcMode != SmilCalcMode.Paced && it.size > 1
        }?.let { vertices ->
            Path().apply {
                moveTo(vertices[0].first.toFloat(), vertices[0].second.toFloat())
                for (i in 1 until vertices.size) lineTo(vertices[i].first.toFloat(), vertices[i].second.toFloat())
            }
        }
        path?.let { MeasuredPath(it, it.measuredLength()) }
    }

    class MeasuredPath(val path: Path, val length: Double)
}

private fun evaluateAnimateMotion(
    state: ActiveSampleState,
    shapeResolver: (SvgNode) -> ResolvedMotionPath?,
): Matrix? {
    val spec = state.spec
    val track = spec.motionTrack ?: return null
    val referenced = spec.mpathNode?.let(shapeResolver)?.path
    val fallback = if (referenced == null) track.fallback else null
    val path = referenced ?: fallback?.path
    if (path == null) {
        // Non-paced coordinate pairs are sampled segment-by-segment, not by path length.
        val points = track.points ?: return null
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
        val p1 = if (spec.calcMode == SmilCalcMode.Discrete) p0 else points[prog.segIndex + 1]
        val dx = p1.first - p0.first
        val dy = p1.second - p0.second
        var x = p0.first + dx * prog.localT
        var y = p0.second + dy * prog.localT
        if (spec.accumulateSum && state.repeatIteration > 0) {
            val endPt = points.last()
            x += endPt.first * state.repeatIteration
            y += endPt.second * state.repeatIteration
        }
        val tangent = if (dx != 0.0 || dy != 0.0) (kotlin.math.atan2(dy, dx) * (180.0 / kotlin.math.PI)).toFloat() else 0f
        return buildMotionMatrix(x.toFloat(), y.toFloat(), tangent, spec.motionRotateMode, spec.motionRotateAngle)
    }

    val totalLength = fallback?.length ?: path.measuredLength()
    val kp = spec.keyPoints
    val fraction: Double = if (kp != null && kp.isNotEmpty()) {
        if (kp.size == 1) {
            kp[0]
        } else {
            val prog = computeSegmentProgress(
                count = kp.size,
                calcMode = spec.calcMode,
                keyTimes = spec.keyTimes,
                keySplines = spec.keySplines,
                pacedFractions = track.pacedFractions,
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
    val sample = path.sampleAtDistance(fraction.coerceIn(0.0, 1.0) * totalLength, closedLoop = false) ?: return null
    var x = sample.x
    var y = sample.y
    if (spec.accumulateSum && state.repeatIteration > 0) {
        val endSample = path.sampleAtDistance(totalLength, closedLoop = false)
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
