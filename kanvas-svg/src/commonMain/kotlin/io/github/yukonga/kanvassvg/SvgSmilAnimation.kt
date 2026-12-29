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
private val readmeSmilValueKeys = arrayOf("from", "to", "by", "values")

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
    val dependencyPhase = when (attributeName) {
        "color-interpolation", "font-size", "gradientUnits", "patternUnits", "maskUnits", "filterUnits" -> 0
        "color" -> 1
        else -> 2
    }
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
    private val eventBegin: Boolean
    val usesEvents: Boolean
    val hasMixedPacing: Boolean
    val timeline: SmilTimeline

    init {
        // Instance times change on events and seeks, but their dependency graph does not.
        var beginEvent = false
        var endEvent = false
        var dependencies = false
        var mixed = false
        for (i in specs.indices) {
            val spec = specs[i]
            if (spec.valueTrack?.mixedPacing == true) mixed = true
            for (j in spec.beginSpecs.indices) when (spec.beginSpecs[j]) {
                is SmilTimeSpec.Event -> beginEvent = true
                is SmilTimeSpec.Syncbase, is SmilTimeSpec.Repeat -> dependencies = true
                is SmilTimeSpec.Offset, SmilTimeSpec.Indefinite -> Unit
            }
            for (j in spec.endSpecs.indices) when (spec.endSpecs[j]) {
                is SmilTimeSpec.Event -> endEvent = true
                is SmilTimeSpec.Syncbase, is SmilTimeSpec.Repeat -> dependencies = true
                is SmilTimeSpec.Offset, SmilTimeSpec.Indefinite -> Unit
            }
        }
        eventBegin = beginEvent
        usesEvents = beginEvent || endEvent
        hasMixedPacing = mixed
        timeline = SmilTimeline(specs, dependencies)
    }
    // Only the immutable membership is shared. Frozen snapshots and work charges are per frame.
    val historySpecs by lazy { specs.groupBy { it.target } }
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
    val attributes = HashMap<String, SmilSampledValue>(2)
    var xml: MutableMap<String, String>? = null
        private set
    var css: MutableMap<String, String>? = null
        private set
    var scoped: ((SvgStyle, SmilCoordinates?, String?) -> SmilNodeSample)? = null
    var pacedCoordinates: Set<String>? = null
    var cachedShape: SvgGeometry? = null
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
        val destination = if (cssTarget) css ?: HashMap<String, String>(2).also { css = it }
            else xml ?: HashMap<String, String>(2).also { xml = it }
        destination[attr] = value
    }

    // Only typed geometry is already a normalized, context-free literal. XML
    // attributes instead enter the cascade below the normal author declarations.
    fun literalGeometry(inline: List<Declaration>): Map<String, String>? {
        val values = css ?: return null
        if (xml != null || inline.any { it.important }) return null
        for (name in values.keys) {
            when (name) {
                "d" -> if (attributes[name]?.typed !is TypedAnimValue.SvgPathCommands) return null
                "points" -> if (attributes[name]?.typed !is TypedAnimValue.NumList) return null
                else -> return null
            }
        }
        return values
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
    for (valueKey in readmeSmilValueKeys) {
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

internal class SmilSource(val node: SvgNode, val parent: SvgNode)

internal fun compileSmilDocumentPlan(document: SvgDocument, animations: List<SmilSource>): SmilDocumentPlan {
    if (animations.isEmpty()) return emptySmilPlan
    val readme = document.input == SvgInput.Readme
    val specs = ArrayList<SmilAnimationSpec>(minOf(animations.size, MAX_SMIL_ANIMATIONS))
    val compiler = SmilValueCompiler()
    var needsContext = false
    for (i in animations.indices) {
        if (specs.size >= MAX_SMIL_ANIMATIONS) break
        val source = animations[i]
        val spec = parseSmilAnimationNode(specs.size, source.node, source.parent, document, readme, compiler) ?: continue
        if (spec.valueTrack?.needsContext == true) needsContext = true
        specs.add(spec)
    }
    if (specs.isEmpty()) return emptySmilPlan

    val links = if (needsContext) document.nodeIndex.links else emptyMap()
    return SmilDocumentPlan(specs, links)
}

private fun parseSmilAnimationNode(
    index: Int,
    node: SvgNode,
    parent: SvgNode,
    document: SvgDocument,
    readme: Boolean,
    compiler: SmilValueCompiler,
): SmilAnimationSpec? {
    if (!node.passesRenderingConditions()) return null
    val href = node["href"]
    val target = if (href != null) {
        val targetId = svgHref(href) ?: return null
        document.ids[targetId] ?: return null
    } else parent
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
            val count = smilNumber(raw)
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
        val nums = splitSmilSemicolonList(raw).map { smilNumber(it) ?: return null }
        if (nums.isEmpty() || nums.any { !it.isFinite() || it < 0.0 || it > 1.0 }) return null
        for (i in 1 until nums.size) if (nums[i] < nums[i - 1]) return null
        if (nums.first() != 0.0) return null
        if (calcMode != SmilCalcMode.Discrete && nums.size > 1 && nums.last() != 1.0) return null
        nums
    }

    val keySplines = node["keySplines"]?.let { raw ->
        val splines = splitSmilSemicolonList(raw).map { item ->
            val coords = parseDoubleList(item, spline = true) ?: return null
            if (coords.size != 4 || coords.any { it < 0.0 || it > 1.0 }) return null
            SmilCubicSpline(coords[0], coords[1], coords[2], coords[3])
        }
        splines
    }

    val keyPoints = if (tag == "animateMotion") {
        node["keyPoints"]?.let { raw ->
            val pts = splitSmilSemicolonList(raw).map { smilNumber(it) ?: return null }
            if (pts.isEmpty() || pts.any { !it.isFinite() || it < 0.0 || it > 1.0 }) return null
            pts
        }
    } else null

    val transformType = if (tag == "animateTransform") {
        val rawType = node["type"]?.trim()?.lowercase() ?: "translate"
        when (rawType) {
            "translate", "scale", "rotate", "skewx", "skewy" -> rawType
            else -> return null
        }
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
        // Value tracks already own their typed keyframes. Only the transform
        // and motion compilers need the split strings during spec construction.
        valuesList = if (tag == "animateTransform" || tag == "animateMotion") valuesList else null,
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
    var separator = raw.indexOf(';')
    if (separator < 0) return listOf(raw.trim())
    val items = ArrayList<String>()
    var start = 0
    while (true) {
        var end = if (separator < 0) raw.length else separator
        while (start < end && raw[start].isWhitespace()) start++
        while (end > start && raw[end - 1].isWhitespace()) end--
        // SMIL ignores one trailing semicolon, not interior empty values.
        if (separator < 0 && end == start) break
        items.add(raw.substring(start, end))
        if (separator < 0) break
        start = separator + 1
        separator = raw.indexOf(';', start)
    }
    return items
}

private val zeroBegin = listOf(SmilTimeSpec.Offset(0.0))

private fun parseSmilTimingList(raw: String?, defaultZeroIfOmitted: Boolean, allowEvents: Boolean): List<SmilTimeSpec> {
    if (raw == null || raw.isBlank()) {
        return if (defaultZeroIfOmitted) zeroBegin else emptyList()
    }
    if (';' !in raw) {
        val spec = parseSingleSmilTimeSpec(raw, allowEvents) ?: return emptyList()
        return listOf(spec)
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
    var end = s.length
    val factor = when (s.last().lowercaseChar()) {
        's' -> {
            end--
            if (end > 0 && s[end - 1].lowercaseChar() == 'm') {
                end--
                0.001
            } else 1.0
        }
        'h' -> { end--; 3600.0 }
        'n' -> {
            if (!s.endsWith("min", ignoreCase = true)) return null
            end -= 3
            60.0
        }
        else -> 1.0
    }
    while (end > 0 && s[end - 1].isWhitespace()) end--
    if (end == 0) return null
    if (s[0] !in '0'..'9' && s[0] != '.') return null
    val num = smilNumber(s, 0, end) ?: return null
    if (!num.isFinite() || num < 0.0) return null
    return (num * factor).takeIf(Double::isFinite)
}

internal class SmilInterval(
    val begin: Double,
    val end: Double, // Double.POSITIVE_INFINITY if indefinite active duration
    val simpleDur: Double, // Double.POSITIVE_INFINITY if dur="indefinite"
    val naturalActiveDur: Double = end - begin, // duration before `min` extension (SMIL 3.0 §5.4.3)
    val naturalEnd: Double = minOf(end, smilBoundary(begin + naturalActiveDur)),
) {

    override fun equals(other: Any?): Boolean =
        other is SmilInterval && begin == other.begin && end == other.end &&
            simpleDur == other.simpleDur && naturalActiveDur == other.naturalActiveDur

    override fun hashCode(): Int =
        ((begin.hashCode() * 31 + end.hashCode()) * 31 + simpleDur.hashCode()) * 31 + naturalActiveDur.hashCode()
}

/** Immutable after construction. Reuse must preserve both the lookahead cutoff and its work charge. */
internal class SmilTimeline(private val specs: List<SmilAnimationSpec>, hasDependencies: Boolean) {
    private val maxPasses = if (hasDependencies) MAX_SMIL_SYNCBASE_PASSES else 1
    private val byId: Map<String, SmilAnimationSpec> = if (!hasDependencies) emptyMap() else {
        val ids = HashMap<String, SmilAnimationSpec>()
        for (spec in specs) {
            if (spec.id != null && spec.id !in ids) ids[spec.id] = spec
        }
        ids
    }
    private var lower = Double.NEGATIVE_INFINITY
    private var upper = Double.POSITIVE_INFINITY
    var work = 0
        private set
    val intervals = resolveSmilIntervals(specs, byId, maxPasses, SMIL_PLAN_HORIZON, emptyList(), this) { cost ->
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

    fun resolve(horizon: Double, events: List<SmilEventTrigger>, chargeWork: (Int) -> Unit): Array<List<SmilInterval>> =
        resolveSmilIntervals(specs, byId, maxPasses, horizon, events, chargeWork = chargeWork)
}

/** Returns when every SMIL interval has ended given [events], 0 when none started, or null when indefinite. */
internal fun smilActiveUntilMillis(plan: SmilDocumentPlan, events: List<SmilEventTrigger>): Long? {
    if (!plan.isAnimated) return 0L
    if (events.isEmpty()) return plan.timeline.endMillis
    val horizon = events.maxOf { it.timestampSeconds } + SMIL_PLAN_HORIZON
    var end = 0.0
    // Match the frame's initial charge before it resolves an event-dependent schedule.
    var remainingBudget = SVG_MAX_WORK - plan.specs.size
    for (intervals in plan.timeline.resolve(horizon, events) { work ->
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
    byId: Map<String, SmilAnimationSpec>,
    maxPasses: Int,
    horizonSeconds: Double,
    events: List<SmilEventTrigger>,
    timeline: SmilTimeline? = null,
    chargeWork: (Int) -> Unit,
): Array<List<SmilInterval>> {
    val current = Array<List<SmilInterval>>(specs.size) { emptyList() }
    for (pass in 0 until maxPasses) {
        var changed = false
        for (i in specs.indices) {
            val spec = specs[i]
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
    val singleStart = if (spec.endSpecs.isEmpty()) spec.beginSpecs.singleOrNull() as? SmilTimeSpec.Offset else null
    if (singleStart != null) {
        // Exactly one timing token and one begin instance, even on later syncbase passes.
        chargeWork(2)
        if (resolved[spec.index].isNotEmpty()) return resolved[spec.index]
    }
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

    fun interval(begin: Double, duration: Double): SmilInterval {
        var active = maxOf(duration, spec.minSeconds)
        if (spec.maxSeconds != null) active = minOf(active, spec.maxSeconds)
        val end = if (active.isFinite()) smilBoundary(begin + active) else Double.POSITIVE_INFINITY
        val naturalEnd = if (duration < active) minOf(end, smilBoundary(begin + duration)) else end
        return SmilInterval(begin, end, simpleDur, minOf(duration, active), naturalEnd)
    }
    if (singleStart != null) return listOf(interval(smilBoundary(singleStart.seconds), naturalRepeatActiveDur))

    val beginTimes = collectInstanceTimes(spec, spec.beginSpecs, byId, resolved, events, chargeWork)
    if (beginTimes.isEmpty()) return emptyList()
    val endTimes = if (spec.endSpecs.isEmpty()) emptyList()
        else collectInstanceTimes(spec, spec.endSpecs, byId, resolved, events, chargeWork)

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
        // Under restart="always", an earlier interval still active at `b` is cut short at `b`.
        if (spec.restart == SmilRestartMode.Always && result.isNotEmpty()) {
            val last = result.last()
            if (b >= last.begin && b < last.end) {
                val elapsed = smilElapsed(b, last.begin, last.simpleDur)
                result[result.lastIndex] = SmilInterval(last.begin, b, last.simpleDur, minOf(last.naturalActiveDur, elapsed))
            }
        }

        val next = interval(b, unextendedActiveDur)
        result.add(next)
        previousIntervalEnd = next.end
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
    var index = intervals.lastIndex
    while (index >= 0 && intervals[index].begin > time) index--
    if (index < 0) return null
    val interval = intervals[index]
    if (time >= interval.end && spec.fill != SmilFillMode.Freeze) return null
    val begin = interval.begin
    // A min extension holds the natural end value (§5.4.3), not a new repeat.
    val end = interval.naturalEnd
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

private fun compareSmilPriority(a: ActiveSampleState, b: ActiveSampleState): Int {
    val phase = a.spec.dependencyPhase.compareTo(b.spec.dependencyPhase)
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

    private val specs = plan.historySpecs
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
            if (until != null && spec.attributeName != until.attributeName && spec.dependencyPhase >= until.dependencyPhase) continue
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
    if (!plan.isAnimated) return SmilEvaluatedSample.Empty
    val t = (sampleTimeMillis.coerceAtLeast(0L)).toDouble() / 1000.0
    chargeWork(plan.specs.size)

    val horizon = t + 1.0
    val timeline = if (events.isEmpty() || !plan.usesEvents) plan.timeline else null
    val intervalsBySpec = if (timeline != null && timeline.covers(horizon)) {
        chargeWork(timeline.work)
        timeline.intervals
    } else {
        plan.timeline.resolve(horizon, events, chargeWork)
    }

    // Sample contextual dependencies first, then order each sandwich by activation time
    // and document order. Restarts can change priority even with a precompiled timeline.
    val depth = plan.depth
    fun compare(a: ActiveSampleState, b: ActiveSampleState): Int {
        val level = if (depth == null) 0 else depth[a.spec.index].compareTo(depth[b.spec.index])
        return if (level != 0) level else compareSmilPriority(a, b)
    }
    val activeStates = ArrayList<ActiveSampleState>(plan.specs.size)
    var sorted = true
    var hasFrozen = false
    var animatedInterpolation = false
    var animatedDependencies = false
    var hasContext = false
    var readsDependencies = false
    for (spec in plan.specs) {
        val state = sampleState(spec, intervalsBySpec[spec.index], t) ?: continue
        if (sorted && activeStates.isNotEmpty() && compare(activeStates.last(), state) > 0) sorted = false
        activeStates.add(state)
        if (state.frozenAt != null) hasFrozen = true
        when (spec.attributeName) {
            "color-interpolation" -> {
                animatedInterpolation = true
                animatedDependencies = true
            }
            "color", "font-size" -> animatedDependencies = true
        }
        if (spec.valueTrack?.needsContext == true) {
            hasContext = true
            if (spec.dependencyPhase > 0) readsDependencies = true
        }
    }
    if (activeStates.isEmpty()) return SmilEvaluatedSample.Empty
    if (!sorted) activeStates.sortWith(::compare)

    val nodes = HashMap<SvgNode, SmilNodeSample>()
    var transformOverrides: MutableMap<SvgNode, Matrix>? = null
    var motionOverrides: MutableMap<SvgNode, Matrix>? = null
    val frame = SmilFrameValues(chargeWork)
    val viewports = if (plan.hasMixedPacing) HashMap<SvgStyle, SvgViewport>() else null
    val history = if (hasFrozen) {
        chargeWork(plan.specs.size)
        SmilHistory(plan, intervalsBySpec, baseStyles(), chargeWork)
    } else null
    val needsCascade = history != null || animatedDependencies && readsDependencies
    val dependencyStyles = if (needsCascade) baseStyles() else null
    val millis = sampleTimeMillis.toDouble()
    val inherited = if (hasContext) HashMap<SvgNode, SvgStyle>() else null
    val underlying = if (hasContext) HashMap<SvgNode, SvgStyle>() else null
    fun resolveStyle(node: SvgNode, withAnimations: Boolean): SvgStyle {
        val sample = if (withAnimations) nodes[node] else null
        val cache = requireNotNull(if (sample == null) underlying else inherited)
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
        val phase = spec.dependencyPhase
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
    val scoped = if (hasContext || plan.pacedCoordinates.isNotEmpty()) {
        HashMap<SvgNode, MutableMap<String, MutableList<ActiveSampleState>>>()
    } else null
    if (scoped != null) for (state in activeStates) {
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
                    val motions = motionOverrides ?: HashMap<SvgNode, Matrix>().also { motionOverrides = it }
                    val existing = motions[spec.target]
                    if (existing != null && spec.additiveSum) {
                        existing.preConcat(motionMat)
                    } else {
                        motions[spec.target] = motionMat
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
                        val transforms = transformOverrides ?: HashMap<SvgNode, Matrix>().also { transformOverrides = it }
                        val existing = transforms[spec.target]
                        if (existing != null && (spec.additiveSum || implicitBy)) {
                            existing.preConcat(mat)
                        } else {
                            if (!spec.additiveSum && !implicitBy) {
                                // Replace the host's base XML & CSS transform as well.
                                nodes.getOrPut(spec.target, ::SmilNodeSample).record("transform", "none", SmilAttributeType.Css)
                            }
                            transforms[spec.target] = mat
                        }
                    }
                }
            }
            "set", "animate", "animateColor" -> {
                val attr = spec.attributeName ?: continue
                scoped?.get(spec.target)?.get(attr)?.add(state)
                val track = spec.valueTrack
                val style = if (track != null && (track.needsStyle(baseStyles) || animatedInterpolation && track.hasColors)) {
                    resolveStyle(spec.target, withAnimations = false)
                } else null
                sampleValue(state, nodes.getOrPut(spec.target, ::SmilNodeSample), style, null, millis)
            }
        }
    }

    if (scoped != null) for ((target, properties) in scoped) {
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
    return SmilEvaluatedSample(nodes, transformOverrides.orEmpty(), motionOverrides.orEmpty())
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

private val smilImportant = Regex("![\\s]*important\\s*$", RegexOption.IGNORE_CASE)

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
            val cleaned = rawVal.replace(smilImportant, "").trim()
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
    // Keyframes own the normalized command structure. Every interpolated or
    // additive result needs just one packed parameter array, including arc flags.
    class SvgPathCommands(
        val structure: List<PathCmd>, private val count: Int, private val packed: DoubleArray? = null,
    ) : TypedAnimValue {
        fun zero() = SvgPathCommands(structure, count, DoubleArray(count))

        inline fun combine(other: SvgPathCommands, operation: (Double, Double) -> Double): SvgPathCommands {
            val result = DoubleArray(count)
            var offset = 0
            for (i in structure.indices) {
                val left = structure[i].args
                val right = other.structure[i].args
                for (j in left.indices) {
                    result[offset] = operation(packed?.get(offset) ?: left[j], other.packed?.get(offset) ?: right[j])
                    offset++
                }
            }
            return SvgPathCommands(structure, count, result)
        }

        inline fun forEachCommand(visit: (PathCmd, DoubleArray, Int) -> Unit) {
            var offset = 0
            for (i in structure.indices) {
                val command = structure[i]
                visit(command, packed ?: command.args, offset)
                if (packed != null) offset += command.args.size
            }
        }
    }
    class DiscreteString(val text: String, val contextualColor: Boolean = false) : TypedAnimValue
}

internal class PathCmd(val verb: Char, val args: DoubleArray) {
    fun isArcFlag(index: Int) = verb == 'A' && (index == 3 || index == 4)
}

// SVG 2 #DProperty: implicit repetitions count as commands, but shorthand and
// its longhand are different types. Each verb has a fixed arity.
internal fun compatiblePathCommands(a: List<PathCmd>, b: List<PathCmd>): Boolean =
    a.size == b.size && a.indices.all { a[it].verb == b[it].verb }

// A path can omit separators (e.g. 5-3 or .3.4); a length may instead end in 'em'.
// Only consume an exponent when it has digits. Short decimal significands and their
// divisors fit exactly in Double, so scanning them once needs no token strings.
private class SmilNumberReader(private val data: String) {
    var pos = 0

    fun unit(): String? {
        if (pos == data.length) return ""
        for (i in pos until data.length) {
            val c = data[i]
            if (c != '%' && c !in 'a'..'z' && c !in 'A'..'Z') return null
        }
        return data.substring(pos).lowercase()
    }

    fun number(): Double {
        val len = data.length
        if (pos >= len) return Double.NaN
        val start = pos
        val negative = data[pos] == '-'
        if (negative || data[pos] == '+') pos++
        val integer = pos
        var value = 0.0
        while (pos < len && data[pos] in '0'..'9') {
            value = value * 10 + (data[pos++] - '0')
        }
        var digits = pos - integer
        var divisor = 1.0
        if (pos < len && data[pos] == '.') {
            val fraction = ++pos
            while (pos < len && data[pos] in '0'..'9') {
                value = value * 10 + (data[pos++] - '0')
                divisor *= 10
            }
            digits += pos - fraction
        }
        if (digits == 0) return Double.NaN
        if (pos < len && (data[pos] == 'e' || data[pos] == 'E')) {
            val exponent = pos++
            if (pos < len && (data[pos] == '+' || data[pos] == '-')) pos++
            val expDigits = pos
            while (pos < len && data[pos] in '0'..'9') pos++
            if (pos != expDigits) return parseFastDouble(data, start, pos)
            pos = exponent
        }
        if (digits > 15) return parseFastDouble(data, start, pos)
        if (divisor != 1.0) value /= divisor
        return if (negative) -value else value
    }
}

// Use the same platform conversion as before for exceptional tokens and long decimals.
private fun smilNumber(text: String, start: Int = 0, end: Int = text.length): Double? {
    if (end - start <= 15) {
        val n = parseFastDouble(text, start, end)
        if (!n.isNaN()) return n
    }
    return text.substring(start, end).toDoubleOrNull()
}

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
        val commands = ArrayList<PathCmd>()
        val count = readNormalizedPath(trimmed, commands) ?: return TypedAnimValue.DiscreteString(trimmed)
        return TypedAnimValue.SvgPathCommands(commands, count)
    }
    if (attr in smilColorAttributes || trimmed.startsWith('#') || trimmed.startsWith("rgb", true) || trimmed.startsWith("hsl", true)) {
        // currentColor and system colors must not capture the first renderer's theme or color.
        val color = svgColor(trimmed)
        if (!trimmed.startsWith('#') && (trimmed.contains("currentcolor", true) || svgColor(trimmed, darkMode = true) != color)) {
            return TypedAnimValue.DiscreteString(trimmed, contextualColor = true)
        }
        return if (color != null) colorValue(color) else TypedAnimValue.DiscreteString(trimmed)
    }
    val reader = SmilNumberReader(trimmed)
    val num = reader.number()
    val unit = if (num.isFinite()) reader.unit() else null
    if (unit != null) {
        if (unit == "%" && attr in smilFractionAttributes) return TypedAnimValue.NumWithUnit(num / 100.0, "", false)
        val length = (attr in smilHorizontalLengths || attr in smilVerticalLengths || attr in smilOtherLengths) &&
            resolveLength(1f, unit, 1f, 16f, geometryValidationViewport) != null
        return TypedAnimValue.NumWithUnit(num, unit, length)
    }
    if (attr in smilListAttributes) {
        parseDoubleList(trimmed)?.let { return TypedAnimValue.NumList(it, commaSeparated = false) }
    }
    return TypedAnimValue.DiscreteString(trimmed)
}

private fun parseDoubleList(raw: String, spline: Boolean = false): DoubleArray? {
    fun separator(c: Char) = c == ',' || c == ' ' || c in '\t'..'\r'
    var count = 0
    var inNumber = false
    for (c in raw) {
        // Keep the platform's whitespace semantics for non-ASCII input, including
        // the different edge trimming on keySplines.
        if (c.code > 127) {
            val tokens = if (spline) raw.trim().split(numberListSeparator).filter(String::isNotEmpty)
                else raw.trim { it == ',' || it.isWhitespace() }.split(numberListSeparator, limit = 2049)
            if (tokens.size > 2048) return null
            val numbers = DoubleArray(tokens.size)
            for (i in tokens.indices) numbers[i] = tokens[i].toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
            return numbers
        }
        if (separator(c)) {
            inNumber = false
        } else if (!inNumber) {
            if (++count > 2048) return null
            inNumber = true
        }
    }
    if (count == 0) return null
    val numbers = DoubleArray(count)
    var pos = 0
    for (i in numbers.indices) {
        while (separator(raw[pos])) pos++
        val start = pos
        while (pos < raw.length && !separator(raw[pos])) pos++
        numbers[i] = smilNumber(raw, start, pos)?.takeIf(Double::isFinite) ?: return null
    }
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
        a.structure === b.structure || compatiblePathCommands(a.structure, b.structure)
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
        is TypedAnimValue.SvgPathCommands -> a.combine(b as TypedAnimValue.SvgPathCommands) { x, y -> x + (y - x) * t }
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
    base is TypedAnimValue.SvgPathCommands && delta is TypedAnimValue.SvgPathCommands && canInterpolate(base, delta) ->
        base.combine(delta) { x, y -> x + y * scale }
    else -> null
}

private fun formatTypedAnimValue(v: TypedAnimValue): String = when (v) {
    is TypedAnimValue.NumWithUnit -> if (v.unit.isEmpty()) formatSmilFloat(v.value) else "${formatSmilFloat(v.value)}${v.unit}"
    is TypedAnimValue.MixedLength -> v.terms.entries.joinToString(" + ", "calc(", ")") { (unit, value) -> "${formatSmilFloat(value)}$unit" }
    is TypedAnimValue.NumList -> {
        if (v.commaSeparated && v.numbers.size % 2 == 0) {
            buildString {
                for (i in v.numbers.indices step 2) {
                    if (i > 0) append(' ')
                    appendSmilFloat(this, v.numbers[i])
                    append(',')
                    appendSmilFloat(this, v.numbers[i + 1])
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
    is TypedAnimValue.SvgPathCommands -> buildString(v.structure.size * 8) {
        v.forEachCommand { cmd, args, offset ->
            if (length != 0) append(' ')
            append(cmd.verb)
            for (j in cmd.args.indices) {
                append(' ')
                val value = args[offset + j]
                if (cmd.isArcFlag(j)) append(if (value != 0.0) '1' else '0') else appendSmilFloat(this, value)
            }
        }
    }
    is TypedAnimValue.DiscreteString -> v.text
}

private fun appendSmilFloat(out: StringBuilder, value: Double) {
    val whole = value.toInt()
    if (whole.toDouble() == value) {
        out.append(whole)
    } else {
        // Match the geometry backend exactly. A small nonzero coordinate must
        // survive a cascade or instance that consumes the serialized path.
        val coordinate = value.toFloat()
        if (coordinate.isFinite()) out.append(coordinate) else out.append('0')
    }
}

private fun formatSmilFloat(value: Double): String {
    if (!value.isFinite()) return "0"
    val rounded = value.roundToLong()
    if (abs(value - rounded.toDouble()) < 1e-6 && abs(value) < 9e15) return rounded.toString()
    val f = value.toFloat()
    return if (f.isFinite()) f.toString() else "0"
}

private fun expandedValueWork(value: TypedAnimValue): Int = when (value) {
    is TypedAnimValue.SvgPathCommands -> (value.structure.size + 3) / 4
    is TypedAnimValue.NumList -> (value.numbers.size + 15) / 16
    else -> 0
}

/** The base is shared by all tracks on a target, not copied once per `to` animation. */
private class SmilValueCompiler {
    private var bases: MutableMap<SvgNode, MutableMap<String, SmilSampledValue>>? = null
    private var paths: Array<SmilSampledValue?>? = null
    private var remaining = SVG_MAX_WORK * 4

    fun parse(text: String, attr: String): TypedAnimValue {
        // Path keyframes often recur, including across tracks. Reuse only immutable
        // command data, and account for each occurrence as if parsed independently.
        val value = if (attr == "d") {
            // One probe per occurrence, even when many different path strings hash to the same slot.
            val cache = paths ?: arrayOfNulls<SmilSampledValue>(128).also { paths = it }
            val hash = text.hashCode()
            val slot = (hash xor (hash ushr 16)) and cache.lastIndex
            cache[slot]?.takeIf { it.text == text }?.typed ?: parseTypedAnimValue(text, attr).also {
                if (it is TypedAnimValue.SvgPathCommands) cache[slot] = SmilSampledValue(text, it)
            }
        } else parseTypedAnimValue(text, attr)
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
            List(values.size) { parse(values[it], attr) }
        } else {
            val last = parse(to ?: requireNotNull(by), attr)
            if (from == null) listOf(last) else listOf(parse(from, attr), last)
        }
        val base = if (additive || kind == SmilValueKind.By || kind == SmilValueKind.To) {
            val cache = bases ?: HashMap<SvgNode, MutableMap<String, SmilSampledValue>>().also { bases = it }
            cache.getOrPut(target, ::HashMap).getOrPut(attribute) {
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
    private var firstFormatted: TypedAnimValue? = null
    private var firstText = ""
    private var formatted: MutableMap<TypedAnimValue, String>? = null
    private var lastFrom: TypedAnimValue? = null
    private var lastTo: TypedAnimValue? = null
    private var lastProgress = 0.0
    private var lastInterpolation: TypedAnimValue? = null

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

    // Scoped replays and shared keyframes can use the same interpolation. Cache
    // only this step, never a target's additive base, accumulation or cascade.
    fun interpolate(a: TypedAnimValue, b: TypedAnimValue, t: Double): TypedAnimValue {
        if (t <= 0.0) return a
        if (t >= 1.0) return b
        if (a !is TypedAnimValue.SvgPathCommands && a !is TypedAnimValue.NumList) return lerpTypedValue(a, b, t)
        chargeExpansion(a)
        if (lastFrom === a && lastTo === b && lastProgress == t) return requireNotNull(lastInterpolation)
        lastFrom = a
        lastTo = b
        lastProgress = t
        return lerpTypedValue(a, b, t).also { lastInterpolation = it }
    }

    fun format(value: TypedAnimValue): String {
        if (value is TypedAnimValue.DiscreteString) chargeText(value.text)
        if (value !is TypedAnimValue.SvgPathCommands && value !is TypedAnimValue.NumList) return formatTypedAnimValue(value)
        chargeExpansion(value)
        if (value === firstFormatted) return firstText
        if (firstFormatted == null) {
            firstFormatted = value
            firstText = formatTypedAnimValue(value)
            return firstText
        }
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
    val contextual: Boolean
    val hasColors: Boolean
    init {
        var hasContextual = false
        var hasRgba = false
        for (i in source.indices) {
            val value = source[i]
            if (isContextualColor(value)) {
                hasContextual = true
                break
            }
            if (value is TypedAnimValue.RgbaColor) hasRgba = true
        }
        contextual = hasContextual
        hasColors = hasContextual || hasRgba
    }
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
        hasColors && styles().let { it.hasColorInterpolationDeclarations || it.hasCssAnimations }

    private val fixed = !contextual && (kind != SmilValueKind.To || !isContextualColor(base?.typed))
    private val compiled = if (fixed) prepare(source, base?.typed) else null
    private val linearCompiled = if (!fixed || !hasColors) null else lazy {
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
            return if (linear) linearCompiled?.value else compiled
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
        frame.interpolate(a, keyframes[prog.segIndex + 1], prog.localT)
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
    is TypedAnimValue.SvgPathCommands -> v.zero()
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

private val closePathCommand = PathCmd('Z', DoubleArray(0))

internal fun parseNormalizedSvgPathCommands(data: String): List<PathCmd>? {
    val commands = ArrayList<PathCmd>()
    readNormalizedPath(data, commands) ?: return null
    return commands
}

// Tally parameters while decoding so a sampled path can allocate its exact
// result buffer without traversing the keyframes a second time.
private fun readNormalizedPath(data: String, result: ArrayList<PathCmd>): Int? {
    val len = data.length
    val reader = SmilNumberReader(data)

    fun skipWs() {
        while (reader.pos < len) {
            when (data[reader.pos]) {
                ' ', '\t', '\r', '\n', '\u000c' -> reader.pos++
                else -> return
            }
        }
    }
    fun skipCommaWs() {
        skipWs()
        if (reader.pos < len && data[reader.pos] == ',') {
            reader.pos++
            skipWs()
        }
    }
    skipWs()
    if (reader.pos >= len) return null
    val firstChar = data[reader.pos]
    if (firstChar != 'M' && firstChar != 'm') return null

    var count = 0
    var cmd = ' '
    var curX = 0.0
    var curY = 0.0
    var startX = 0.0
    var startY = 0.0

    while (true) {
        skipWs()
        if (reader.pos >= len) break
        val ch = data[reader.pos]
        val isExplicitCommand = ch in 'A'..'Z' || ch in 'a'..'z'
        if (isExplicitCommand) {
            cmd = ch
            reader.pos++
        }
        if (result.size == 4096) return null
        val relative = cmd in 'a'..'z'
        val verb = if (relative) cmd - ('a' - 'A') else cmd
        val arity = when (verb) {
            'Z' -> 0
            'H', 'V' -> 1
            'M', 'L', 'T' -> 2
            'Q', 'S' -> 4
            'C' -> 6
            'A' -> 7
            else -> return null
        }
        val command = if (arity == 0) closePathCommand else PathCmd(verb, DoubleArray(arity))
        val args = command.args
        for (i in args.indices) {
            if (i != 0 || !isExplicitCommand) skipCommaWs() else skipWs()
            // Arc flags are single bits and may touch each other or the next coordinate.
            args[i] = if (command.isArcFlag(i)) {
                if (reader.pos >= len) return null
                when (data[reader.pos++]) {
                    '0' -> 0.0
                    '1' -> 1.0
                    else -> return null
                }
            } else {
                val number = reader.number()
                if (!number.isFinite()) return null
                number
            }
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
        count += arity
        result.add(command)
    }
    return count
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
