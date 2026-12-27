package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Color
import io.github.yukonga.kanvassvg.graphics.Matrix
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

internal val cssAnimationDefaults = mapOf(
    "animation-name" to "none",
    "animation-duration" to "0s",
    "animation-timing-function" to "ease",
    "animation-delay" to "0s",
    "animation-iteration-count" to "1",
    "animation-direction" to "normal",
    "animation-fill-mode" to "none",
    "animation-play-state" to "running",
)

internal val cssAnimationProperties = listOf(
    "animation-name",
    "animation-duration",
    "animation-timing-function",
    "animation-delay",
    "animation-iteration-count",
    "animation-direction",
    "animation-fill-mode",
    "animation-play-state",
)

private val cssDisallowedKeyframeProperties = setOf(
    "animation",
    "animation-name",
    "animation-duration",
    "animation-timing-function",
    "animation-delay",
    "animation-iteration-count",
    "animation-direction",
    "animation-fill-mode",
    "animation-play-state",
    "transition",
    "transition-property",
    "transition-duration",
    "transition-timing-function",
    "transition-delay",
)

private val animationDirections = setOf("normal", "reverse", "alternate", "alternate-reverse")
private val animationFillModes = setOf("none", "forwards", "backwards", "both")
private val animationPlayStates = setOf("running", "paused")
private val disallowedKeyframeNames = setOf("none", "initial", "inherit", "unset", "default", "revert", "revert-layer")

internal sealed interface CssTimingFunction {
    fun evaluate(t: Double, beforeFlag: Boolean = false): Double

    class CubicBezier(val x1: Double, val y1: Double, val x2: Double, val y2: Double) : CssTimingFunction {
        override fun evaluate(t: Double, beforeFlag: Boolean): Double {
            if (t <= 0.0) return 0.0
            if (t >= 1.0) return 1.0
            if (x1 == y1 && x2 == y2) return t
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

    enum class StepPosition { JumpStart, JumpEnd, JumpNone, JumpBoth }

    class Steps(val steps: Int, val position: StepPosition) : CssTimingFunction {
        override fun evaluate(t: Double, beforeFlag: Boolean): Double {
            var currentStep = floor(t * steps.toDouble()).toLong()
            if (position == StepPosition.JumpStart || position == StepPosition.JumpBoth) {
                currentStep += 1L
            }
            if (beforeFlag && (t * steps.toDouble()) % 1.0 == 0.0) {
                currentStep -= 1L
            }
            if (t >= 0.0 && currentStep < 0L) currentStep = 0L
            val connects: Long = when (position) {
                StepPosition.JumpNone -> steps.toLong() - 1L
                StepPosition.JumpBoth -> steps.toLong() + 1L
                StepPosition.JumpStart, StepPosition.JumpEnd -> steps.toLong()
            }
            if (t <= 1.0 && currentStep > connects) currentStep = connects
            return currentStep.toDouble() / connects.toDouble()
        }
    }

    data object Linear : CssTimingFunction {
        override fun evaluate(t: Double, beforeFlag: Boolean): Double = t
    }

    companion object {
        val Ease = CubicBezier(0.25, 0.1, 0.25, 1.0)
        val EaseIn = CubicBezier(0.42, 0.0, 1.0, 1.0)
        val EaseOut = CubicBezier(0.0, 0.0, 0.58, 1.0)
        val EaseInOut = CubicBezier(0.42, 0.0, 0.58, 1.0)
        val StepStart = Steps(1, StepPosition.JumpStart)
        val StepEnd = Steps(1, StepPosition.JumpEnd)
    }
}

internal fun parseCssTimingFunction(raw: String): CssTimingFunction? {
    val trimmed = raw.trim()
    return when (trimmed.lowercase()) {
        "linear" -> CssTimingFunction.Linear
        "ease" -> CssTimingFunction.Ease
        "ease-in" -> CssTimingFunction.EaseIn
        "ease-out" -> CssTimingFunction.EaseOut
        "ease-in-out" -> CssTimingFunction.EaseInOut
        "step-start" -> CssTimingFunction.StepStart
        "step-end" -> CssTimingFunction.StepEnd
        else -> {
            val open = trimmed.indexOf('(')
            if (open < 0 || !trimmed.endsWith(')')) return null
            val fn = trimmed.substring(0, open).trim().lowercase()
            val body = trimmed.substring(open + 1, trimmed.lastIndex).trim()
            when (fn) {
                "cubic-bezier" -> {
                    val parts = splitTopLevelCommaList(body) ?: return null
                    if (parts.size != 4) return null
                    val nums = parts.map { cssNumericValue(it.trim()) ?: return null }
                    if (nums[0] !in 0.0..1.0 || nums[2] !in 0.0..1.0) return null
                    CssTimingFunction.CubicBezier(nums[0], nums[1], nums[2], nums[3])
                }
                "steps" -> {
                    val parts = splitTopLevelCommaList(body) ?: return null
                    if (parts.size !in 1..2) return null
                    val n = parts[0].trim().toIntOrNull() ?: return null
                    val pos = when (parts.getOrNull(1)?.trim()?.lowercase()) {
                        null, "end", "jump-end" -> CssTimingFunction.StepPosition.JumpEnd
                        "start", "jump-start" -> CssTimingFunction.StepPosition.JumpStart
                        "jump-none" -> CssTimingFunction.StepPosition.JumpNone
                        "jump-both" -> CssTimingFunction.StepPosition.JumpBoth
                        else -> return null
                    }
                    if (pos == CssTimingFunction.StepPosition.JumpNone && n < 2 || n < 1) return null
                    CssTimingFunction.Steps(n, pos)
                }
                else -> null
            }
        }
    }
}

internal fun parseCssTimeSeconds(raw: String, allowNegative: Boolean): Double? {
    val s = raw.trim().lowercase()
    val (numPart, scale) = when {
        s.endsWith("ms") -> s.dropLast(2) to 0.001
        s.endsWith("s") -> s.dropLast(1) to 1.0
        else -> return null
    }
    val num = cssNumericValue(numPart) ?: return null
    if (!allowNegative && num < 0.0) return null
    return (num * scale).takeIf(Double::isFinite)
}

internal fun splitTopLevelCommaList(raw: String, maxItems: Int = 64): List<String>? {
    val cursor = CssCursor(raw)
    val items = ArrayList<String>()
    do {
        val part = cursor.until(",").trim()
        if (part.isEmpty() || items.size >= maxItems) return null
        items.add(part)
    } while (cursor.take() == ',')
    return if (cursor.ended) items else null
}

internal fun validCssAnimationProperty(property: String, value: String): Boolean {
    val items = splitTopLevelCommaList(value) ?: return false
    return items.all { part ->
        val lower = part.lowercase()
        when (property) {
            "animation-name" -> lower == "none" || validCssKeyframeName(part) != null
            "animation-duration" -> parseCssTimeSeconds(part, allowNegative = false) != null
            "animation-delay" -> parseCssTimeSeconds(part, allowNegative = true) != null
            "animation-timing-function" -> parseCssTimingFunction(part) != null
            "animation-iteration-count" -> lower == "infinite" || cssNumericValue(part)?.let { it >= 0.0 } == true
            "animation-direction" -> lower in animationDirections
            "animation-fill-mode" -> lower in animationFillModes
            "animation-play-state" -> lower in animationPlayStates
            else -> false
        }
    }
}

internal fun validCssKeyframeName(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val cursor = CssCursor(trimmed)
    val first = cursor.peek() ?: return null
    if (first == '\'' || first == '"') {
        cursor.take()
        val str = cursor.string(first) ?: return null
        // CSS Animations 1 §3.2: <string> keyframe names have no forbidden values (including "none" and "").
        return if (cursor.ended) str else null
    }
    val ident = cursor.ident() ?: return null
    if (!cursor.ended) return null
    if (ident.lowercase() in disallowedKeyframeNames) return null
    return ident
}

/**
 * Expands CSS Animations 1 §3.9 `animation` shorthand (comma-separated list of single-animation specs).
 */
internal fun parseCssAnimationShorthand(value: String): Map<String, String>? {
    val items = splitTopLevelCommaList(value) ?: return null
    val perLayer = items.map { parseSingleAnimationShorthand(it) ?: return null }
    return cssAnimationProperties.associateWith { prop ->
        val def = requireNotNull(cssAnimationDefaults[prop])
        perLayer.joinToString(", ") { it[prop] ?: def }
    }
}

private fun parseSingleAnimationShorthand(raw: String): Map<String, String>? {
    val tokens = tokenizeCssAnimationLayer(raw) ?: return null
    if (tokens.isEmpty()) return null
    var duration: String? = null
    var delay: String? = null
    var timing: String? = null
    var iterCount: String? = null
    var direction: String? = null
    var fillMode: String? = null
    var playState: String? = null
    var name: String? = null

    for (tok in tokens) {
        val lower = tok.lowercase()
        when {
            duration == null && parseCssTimeSeconds(tok, allowNegative = false) != null -> duration = tok
            duration != null && delay == null && parseCssTimeSeconds(tok, allowNegative = true) != null -> delay = tok
            timing == null && parseCssTimingFunction(tok) != null -> timing = tok
            iterCount == null && (lower == "infinite" || cssNumericValue(tok)?.let { it >= 0.0 } == true) -> iterCount = tok
            direction == null && lower in animationDirections -> direction = lower
            fillMode == null && lower in animationFillModes -> fillMode = lower
            playState == null && lower in animationPlayStates -> playState = lower
            name == null && (lower == "none" || validCssKeyframeName(tok) != null) -> name = tok
            else -> return null
        }
    }
    return buildMap {
        name?.let { put("animation-name", it) }
        duration?.let { put("animation-duration", it) }
        timing?.let { put("animation-timing-function", it) }
        delay?.let { put("animation-delay", it) }
        iterCount?.let { put("animation-iteration-count", it) }
        direction?.let { put("animation-direction", it) }
        fillMode?.let { put("animation-fill-mode", it) }
        playState?.let { put("animation-play-state", it) }
    }
}

private fun tokenizeCssAnimationLayer(source: String): List<String>? {
    val cursor = CssCursor(source)
    val tokens = ArrayList<String>(8)
    while (!cursor.ended) {
        cursor.skipSpace()
        if (cursor.ended) break
        if (tokens.size > 10) return null
        val start = cursor.position
        var quote: Char? = null
        var parens = 0
        while (!cursor.ended) {
            val ch = cursor.peek() ?: break
            if (quote == null && parens == 0 && (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '\u000c')) break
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
        if (cursor.position > start) tokens.add(source.substring(start, cursor.position))
    }
    return tokens
}

// --- @keyframes Data Model & Parser ---

internal class CssKeyframeStop(
    val offset: Double, // 0.0..1.0
    val properties: Map<String, String>,
    val timingFunction: CssTimingFunction?,
)

internal class CssKeyframesRule(
    val name: String,
    val stops: List<CssKeyframeStop>,
    val animatedProperties: Set<String>,
)

internal fun parseCssKeyframesRule(
    nameToken: String,
    body: String,
    expandDeclarations: (String) -> List<Pair<String, String>>,
): CssKeyframesRule? {
    val name = validCssKeyframeName(nameToken) ?: return null
    val cursor = CssCursor(body)
    val rawStops = ArrayList<Pair<Double, String>>() // offset -> blockBody
    while (true) {
        cursor.skipSpaceAndComments()
        if (cursor.ended) break
        val selectorRaw = cursor.until("{}").trim()
        if (cursor.take() != '{') return null
        val blockBody = cursor.until("}")
        if (cursor.take() != '}') return null
        val offsets = parseKeyframeSelectorOffsets(selectorRaw) ?: continue
        for (offset in offsets) {
            rawStops.add(offset to blockBody)
        }
        if (rawStops.size > 512) break
    }

    // CSS Animations 1 §3.2: cascade duplicate offsets in document order, and extract per-stop `animation-timing-function`.
    val mergedByOffset = LinkedHashMap<Double, Pair<LinkedHashMap<String, String>, CssTimingFunction?>>()
    val allAnimatedProps = LinkedHashSet<String>()
    for ((offset, blockBody) in rawStops) {
        val decls = expandDeclarations(blockBody)
        val existing = mergedByOffset[offset]
        val propMap = existing?.first ?: LinkedHashMap()
        var stopTiming = existing?.second
        for ((prop, value) in decls) {
            if (prop == "animation-timing-function") {
                parseCssTimingFunction(value)?.let { stopTiming = it }
            } else if (prop !in cssDisallowedKeyframeProperties) {
                propMap[prop] = value
                allAnimatedProps.add(prop)
            }
        }
        mergedByOffset[offset] = propMap to stopTiming
    }

    val sortedStops = mergedByOffset.entries
        .sortedBy { it.key }
        .map { (offset, pair) -> CssKeyframeStop(offset, pair.first, pair.second) }

    return CssKeyframesRule(name, sortedStops, allAnimatedProps)
}

private fun parseKeyframeSelectorOffsets(selectorRaw: String): List<Double>? {
    val cleaned = withoutCssComments(selectorRaw, separateTokens = true).trim()
    val parts = splitTopLevelCommaList(cleaned) ?: return null
    val offsets = ArrayList<Double>(parts.size)
    for (part in parts) {
        val lower = part.trim().lowercase()
        val offset = when {
            lower == "from" -> 0.0
            lower == "to" -> 1.0
            lower.endsWith('%') -> {
                val pct = cssNumericValue(lower.dropLast(1)) ?: return null
                if (pct !in 0.0..100.0) return null
                pct / 100.0
            }
            else -> return null
        }
        offsets.add(offset)
    }
    return offsets.takeIf { it.isNotEmpty() }
}

// --- Active CSS Animation Evaluation ---

internal class CssAnimationTimelineSummary(
    val isAnimated: Boolean,
    val durationMillis: Long?, // null if infinite
)

internal fun evaluateElementCssAnimations(
    baseLookup: (String) -> String?,
    keyframesRegistry: Map<String, CssKeyframesRule>,
    sampleTimeMillis: Long,
    fontSize: Float,
    viewport: SvgViewport?,
    currentColor: Int = Color.BLACK,
    darkMode: Boolean = false,
    substituteVars: ((String) -> String)? = null,
    chargeWork: (Int) -> Unit = {},
): Map<String, String> {
    if (keyframesRegistry.isEmpty()) return emptyMap()
    val namesRaw = baseLookup("animation-name") ?: return emptyMap()
    if (namesRaw.equals("none", ignoreCase = true)) return emptyMap()
    val names = splitTopLevelCommaList(namesRaw) ?: return emptyMap()
    if (names.all { it.equals("none", ignoreCase = true) }) return emptyMap()

    fun listFor(prop: String): List<String> =
        baseLookup(prop)?.let(::splitTopLevelCommaList) ?: listOf(requireNotNull(cssAnimationDefaults[prop]))

    val durations = listFor("animation-duration")
    val timings = listFor("animation-timing-function")
    val delays = listFor("animation-delay")
    val iterCounts = listFor("animation-iteration-count")
    val directions = listFor("animation-direction")
    val fillModes = listFor("animation-fill-mode")
    val playStates = listFor("animation-play-state")

    val nowSec = sampleTimeMillis.coerceAtLeast(0L).toDouble() / 1000.0
    val overrides = LinkedHashMap<String, String>()

    for ((i, rawName) in names.withIndex()) {
        chargeWork(1)
        val kfName = validCssKeyframeName(rawName) ?: continue
        val rule = keyframesRegistry[kfName] ?: continue
        if (rule.animatedProperties.isEmpty()) continue

        val durSec = parseCssTimeSeconds(durations[i % durations.size], allowNegative = false) ?: 0.0
        val defaultTiming = parseCssTimingFunction(timings[i % timings.size]) ?: CssTimingFunction.Ease
        val delaySec = parseCssTimeSeconds(delays[i % delays.size], allowNegative = true) ?: 0.0
        val iterRaw = iterCounts[i % iterCounts.size].trim().lowercase()
        val iterCount: Double = if (iterRaw == "infinite") Double.POSITIVE_INFINITY
            else (cssNumericValue(iterRaw)?.coerceAtLeast(0.0) ?: 1.0)
        val direction = directions[i % directions.size].trim().lowercase()
        val fillMode = fillModes[i % fillModes.size].trim().lowercase()
        val paused = playStates[i % playStates.size].trim().equals("paused", ignoreCase = true)

        val effectiveTimeSec = if (paused) 0.0 else nowSec
        val elapsed = effectiveTimeSec - delaySec

        val activeDur = if (!iterCount.isFinite()) {
            if (durSec == 0.0) 0.0 else Double.POSITIVE_INFINITY
        } else {
            val product = durSec * iterCount
            if (product.isFinite()) product else Double.POSITIVE_INFINITY
        }

        val fillsBackwards = fillMode == "backwards" || fillMode == "both"
        val fillsForwards = fillMode == "forwards" || fillMode == "both"

        var currentIteration: Double
        val rawSimpleProgress: Double
        var inBeforePhase = false
        var inAfterPhase = false

        if (elapsed < 0.0) {
            if (!fillsBackwards) continue
            inBeforePhase = true
            currentIteration = 0.0
            rawSimpleProgress = 0.0
        } else if (elapsed >= activeDur && activeDur.isFinite()) {
            if (!fillsForwards) continue
            inAfterPhase = true
            if (iterCount == 0.0) {
                currentIteration = 0.0
                rawSimpleProgress = 0.0
            } else if (!iterCount.isFinite()) {
                // `dur == 0s` with `infinite` iterations: ends at iteration progress 1.0 with finite parity.
                currentIteration = 0.0
                rawSimpleProgress = 1.0
            } else if (durSec == 0.0) {
                if (iterCount >= 9e15) {
                    currentIteration = 0.0
                    rawSimpleProgress = 1.0
                } else {
                    val whole = floor(iterCount)
                    val frac = iterCount - whole
                    if (frac == 0.0 && iterCount >= 1.0) {
                        currentIteration = (whole - 1.0).coerceAtLeast(0.0)
                        rawSimpleProgress = 1.0
                    } else {
                        currentIteration = whole.coerceAtLeast(0.0)
                        rawSimpleProgress = frac.coerceIn(0.0, 1.0)
                    }
                }
            } else if (iterCount >= 9e15) {
                // IEEE-754 doubles >= 2^53 are always exact integers.
                currentIteration = iterCount - 1.0
                rawSimpleProgress = 1.0
            } else {
                val exactInt = abs(iterCount - iterCount.roundToLong().toDouble()) < 1e-7
                if (exactInt && iterCount >= 1.0) {
                    currentIteration = (iterCount.roundToLong() - 1L).toDouble()
                    rawSimpleProgress = 1.0
                } else {
                    currentIteration = floor(iterCount)
                    rawSimpleProgress = (iterCount - currentIteration).coerceIn(0.0, 1.0)
                }
            }
        } else {
            // In active phase: 0 <= elapsed < activeDur (with durSec > 0)
            val ratio = elapsed / durSec
            if (!ratio.isFinite()) {
                currentIteration = 0.0
                rawSimpleProgress = 0.0
            } else {
                currentIteration = floor(ratio)
                rawSimpleProgress = (ratio - currentIteration).coerceIn(0.0, 1.0)
            }
        }

        val isEvenIteration = !currentIteration.isFinite() || floor(currentIteration % 2.0) == 0.0
        val reverseThisIteration = when (direction) {
            "reverse" -> true
            "alternate" -> !isEvenIteration
            "alternate-reverse" -> isEvenIteration
            else -> false
        }
        val directedProgress = if (reverseThisIteration) 1.0 - rawSimpleProgress else rawSimpleProgress
        // Web Animations 1 §3.5.5: before flag is set only in (before && !reverse) or (after && reverse).
        val stepBeforeFlag = (inBeforePhase && !reverseThisIteration) || (inAfterPhase && reverseThisIteration)

        for (prop in rule.animatedProperties) {
            chargeWork(1 + rule.stops.size)
            val baseVal = overrides[prop] ?: baseLookup(prop) ?: ""
            sampleCssKeyframeProperty(
                prop = prop,
                stops = rule.stops,
                progress = directedProgress,
                beforeFlag = stepBeforeFlag,
                defaultTiming = defaultTiming,
                baseValue = baseVal,
                fontSize = fontSize,
                viewport = viewport,
                currentColor = currentColor,
                darkMode = darkMode,
                substituteVars = substituteVars,
                chargeWork = chargeWork,
            )?.let { sampled ->
                overrides[prop] = sampled
            }
        }
    }

    return overrides
}

private class ResolvedPropStop(
    val offset: Double,
    val value: String,
    val timing: CssTimingFunction,
)

private fun sampleCssKeyframeProperty(
    prop: String,
    stops: List<CssKeyframeStop>,
    progress: Double,
    beforeFlag: Boolean,
    defaultTiming: CssTimingFunction,
    baseValue: String,
    fontSize: Float,
    viewport: SvgViewport?,
    currentColor: Int = Color.BLACK,
    darkMode: Boolean = false,
    substituteVars: ((String) -> String)? = null,
    chargeWork: (Int) -> Unit = {},
): String? {
    val propStops = ArrayList<ResolvedPropStop>(stops.size + 2)
    for (stop in stops) {
        val raw = stop.properties[prop] ?: continue
        val v = if (substituteVars != null && raw.contains("var(", ignoreCase = true)) substituteVars(raw) else raw
        propStops.add(ResolvedPropStop(stop.offset, v, stop.timingFunction ?: defaultTiming))
    }
    if (propStops.isEmpty()) return null
    if (propStops.first().offset > 0.0) {
        val zeroTiming = stops.firstOrNull { it.offset == 0.0 }?.timingFunction ?: defaultTiming
        propStops.add(0, ResolvedPropStop(0.0, baseValue, zeroTiming))
    }
    if (propStops.last().offset < 1.0) {
        propStops.add(ResolvedPropStop(1.0, baseValue, defaultTiming))
    }

    val p = progress.coerceIn(0.0, 1.0)
    if (p <= 0.0) {
        val eased0 = propStops[0].timing.evaluate(0.0, beforeFlag)
        return interpolateCssPropertyValue(prop, propStops[0].value, propStops[1].value, eased0, fontSize, viewport, currentColor, darkMode, chargeWork)
    }
    if (p >= 1.0) {
        val lastIdx = propStops.lastIndex
        val prevIdx = (lastIdx - 1).coerceAtLeast(0)
        val eased1 = propStops[prevIdx].timing.evaluate(1.0, beforeFlag)
        return interpolateCssPropertyValue(prop, propStops[prevIdx].value, propStops[lastIdx].value, eased1, fontSize, viewport, currentColor, darkMode, chargeWork)
    }

    var seg = 0
    for (idx in 0 until propStops.lastIndex) {
        if (p >= propStops[idx].offset && p <= propStops[idx + 1].offset) {
            seg = idx
            if (p < propStops[idx + 1].offset) break
        }
    }
    val s0 = propStops[seg]
    val s1 = propStops[seg + 1]
    val span = s1.offset - s0.offset
    val localT = if (span <= 0.0) 1.0 else ((p - s0.offset) / span).coerceIn(0.0, 1.0)
    val eased = s0.timing.evaluate(localT, beforeFlag)
    return interpolateCssPropertyValue(prop, s0.value, s1.value, eased, fontSize, viewport, currentColor, darkMode, chargeWork)
}

internal fun interpolateCssPropertyValue(
    prop: String,
    fromRaw: String,
    toRaw: String,
    t: Double,
    fontSize: Float = 16f,
    viewport: SvgViewport? = null,
    currentColor: Int = Color.BLACK,
    darkMode: Boolean = false,
    chargeWork: (Int) -> Unit = {},
): String {
    val a = fromRaw.trim()
    val b = toRaw.trim()
    if (a == b) return a
    return interpolateCssPropertyValueOrNull(prop, a, b, t, fontSize, viewport, currentColor, darkMode, chargeWork)
        ?: if (t < 0.5) a else b
}

internal fun interpolateCssPropertyValueOrNull(
    prop: String,
    fromRaw: String,
    toRaw: String,
    t: Double,
    fontSize: Float = 16f,
    viewport: SvgViewport? = null,
    currentColor: Int = Color.BLACK,
    darkMode: Boolean = false,
    chargeWork: (Int) -> Unit = {},
): String? {
    val a = fromRaw.trim()
    val b = toRaw.trim()
    if (a == b) return a

    // 1. Transform list (`transform`)
    if (prop == "transform") {
        interpolateCssTransformProperty(a, b, t, fontSize, viewport)?.let { return it }
    }

    // 2. Individual transforms (`translate`, `rotate`, `scale`)
    if (prop == "translate" || prop == "rotate" || prop == "scale") {
        interpolateIndividualTransformProperty(prop, a, b, t, fontSize, viewport)?.let { return it }
    }

    // 3. CSS `filter` function list
    if (prop == "filter") {
        interpolateCssFilterProperty(a, b, t, fontSize, viewport)?.let { return it }
    }

    // 4. `offset-rotate`
    if (prop == "offset-rotate") {
        val ra = parseCssOffsetRotate(a)
        val rb = parseCssOffsetRotate(b)
        if (ra != null && rb != null && ra.auto == rb.auto) {
            val deg = ra.angleDegrees + (rb.angleDegrees - ra.angleDegrees) * t
            return if (ra.auto) "auto ${formatCssAnimNumber(deg)}deg" else "${formatCssAnimNumber(deg)}deg"
        }
    }

    // 5. `visibility` special CSS rule: visible throughout interpolation if either endpoint is visible!
    if (prop == "visibility") {
        val va = a.lowercase()
        val vb = b.lowercase()
        if ((va == "visible") != (vb == "visible")) {
            return when {
                t <= 0.0 -> va
                t >= 1.0 -> vb
                else -> "visible"
            }
        }
    }

    // 6. Delegate to shared typed interpolation (lengths, percentages, calc, colors, path `d`, number lists)
    return interpolateSharedCssValue(prop, a, b, t, fontSize, viewport, currentColor, darkMode, chargeWork)
}

private val cssSingleQuantityRegex = Regex("^([+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?)([a-zA-Z%]*)$")
private val nonNegativeCssAnimProperties = setOf(
    "width", "height", "r", "rx", "ry", "stroke-width", "font-size", "stroke-miterlimit",
)
private val fractionCssAnimProperties = setOf(
    "opacity", "fill-opacity", "stroke-opacity", "stop-opacity", "flood-opacity", "viewport-fill-opacity",
)

private fun interpolateSharedCssValue(
    prop: String,
    a: String,
    b: String,
    t: Double,
    fontSize: Float,
    viewport: SvgViewport?,
    currentColor: Int = Color.BLACK,
    darkMode: Boolean = false,
    chargeWork: (Int) -> Unit = {},
): String? {
    // Path `d` (stored in SvgStyle already unwrapped from `path("...")` by validatedStyleDeclarations!)
    if (prop == "d") {
        val pa = unwrapCssPathIfNeeded(a)
        val pb = unwrapCssPathIfNeeded(b)
        chargeWork(1 + (pa.length + pb.length) / 32)
        val morphed = interpolateSvgPathDataStrings(pa, pb, t) ?: return null
        return morphed
    }

    // Color properties
    if (prop in setOf("fill", "stroke", "color", "stop-color", "flood-color", "lighting-color", "solid-color", "viewport-fill", "background-color", "border-top-color", "border-right-color", "border-bottom-color", "border-left-color", "outline-color", "text-decoration-color")) {
        val ca = svgColor(a, currentColor, darkMode)
        val cb = svgColor(b, currentColor, darkMode)
        if (ca != null && cb != null) return lerpCssArgbColor(ca, cb, t)
    }

    // Single numeric / dimension / percentage
    val ma = cssSingleQuantityRegex.matchEntire(a)
    val mb = cssSingleQuantityRegex.matchEntire(b)
    if (ma != null && mb != null) {
        val na = ma.groupValues[1].toDoubleOrNull()
        val nb = mb.groupValues[1].toDoubleOrNull()
        val ua = ma.groupValues[2]
        val ub = mb.groupValues[2]
        if (na != null && nb != null && na.isFinite() && nb.isFinite()) {
            // Opacity properties accept <number> or <percentage>; normalize both to unitless [0..1].
            if (prop in fractionCssAnimProperties && (ua.isEmpty() || ua == "%") && (ub.isEmpty() || ub == "%")) {
                val fa = if (ua == "%") na / 100.0 else na
                val fb = if (ub == "%") nb / 100.0 else nb
                return formatCssAnimNumber((fa + (fb - fa) * t).coerceIn(0.0, 1.0))
            }
            if (ua.equals(ub, ignoreCase = true) || na == 0.0 || nb == 0.0) {
                // When one endpoint is 0, adopt the non-zero endpoint's unit (never apply 0px's unit to 50%!).
                val unit = when {
                    ua.equals(ub, ignoreCase = true) -> ua
                    na == 0.0 && nb != 0.0 -> ub.ifEmpty { ua }
                    nb == 0.0 && na != 0.0 -> ua.ifEmpty { ub }
                    else -> ua.ifEmpty { ub }
                }
                var lerped = na + (nb - na) * t
                if (prop in nonNegativeCssAnimProperties && lerped < 0.0) lerped = 0.0
                if (prop == "font-weight") {
                    return lerped.roundToInt().coerceIn(1, 1000).toString()
                }
                if (prop == "z-index") {
                    return lerped.roundToInt().toString()
                }
                return "${formatCssAnimNumber(lerped)}$unit"
            }
            // Mixed CSS length units (e.g. `10px` to `2em` or `50%` to `20px`)
            val isPctA = ua == "%"
            val isPctB = ub == "%"
            if (!isPctA && !isPctB) {
                val pxA = svgLength(a, 0f, Float.NaN, fontSize, viewport)
                val pxB = svgLength(b, 0f, Float.NaN, fontSize, viewport)
                if (pxA.isFinite() && pxB.isFinite()) {
                    var lerped = pxA + (pxB - pxA) * t
                    if (prop in nonNegativeCssAnimProperties && lerped < 0.0) lerped = 0.0
                    return "${formatCssAnimNumber(lerped)}px"
                }
            } else {
                // Mixed length & percentage -> `calc(A * (1 - t) + B * t)`!
                val wA = formatCssAnimNumber(1.0 - t)
                val wB = formatCssAnimNumber(t)
                val termA = "${formatCssAnimNumber(na * (1.0 - t))}${ua.ifEmpty { "px" }}"
                val termB = "${formatCssAnimNumber(nb * t)}${ub.ifEmpty { "px" }}"
                if (wA != "0" && wB != "0") return "calc($termA + $termB)"
                if (wA == "0") return "${formatCssAnimNumber(nb)}${ub.ifEmpty { "px" }}"
                return "${formatCssAnimNumber(na)}${ua.ifEmpty { "px" }}"
            }
        }
    }

    // Space/comma number lists (e.g. `stroke-dasharray`)
    if (prop == "stroke-dasharray" && !a.equals("none", true) && !b.equals("none", true)) {
        val la = a.split(Regex("[\\s,]+")).filter(String::isNotEmpty)
        val lb = b.split(Regex("[\\s,]+")).filter(String::isNotEmpty)
        if (la.isNotEmpty() && lb.isNotEmpty()) {
            val lcmLen = lcmBounded(la.size, lb.size, 128)
            if (lcmLen != null) {
                val parts = ArrayList<String>(lcmLen)
                for (k in 0 until lcmLen) {
                    val item = interpolateSharedCssValue("stroke-width", la[k % la.size], lb[k % lb.size], t, fontSize, viewport)
                        ?: return null
                    parts.add(item)
                }
                return parts.joinToString(" ")
            }
        }
    }

    return null
}

private fun lcmBounded(a: Int, b: Int, limit: Int): Int? {
    fun gcd(x: Int, y: Int): Int = if (y == 0) x else gcd(y, x % y)
    val l = (a.toLong() / gcd(a, b)) * b.toLong()
    return if (l in 1L..limit.toLong()) l.toInt() else null
}

private fun unwrapCssPathIfNeeded(raw: String): String {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("path(", ignoreCase = true) || !trimmed.endsWith(')')) return trimmed
    val cursor = CssCursor(trimmed.substring(5, trimmed.lastIndex).trim())
    val quote = cursor.take() ?: return trimmed
    if (quote != '\'' && quote != '"') return trimmed
    return cursor.string(quote) ?: trimmed
}

internal fun interpolateSvgPathDataStrings(a: String, b: String, t: Double): String? {
    val va = parseSmilNormalizedPathForCss(a) ?: return null
    val vb = parseSmilNormalizedPathForCss(b) ?: return null
    if (va.size != vb.size) return null
    for (i in va.indices) {
        if (va[i].first != vb[i].first || va[i].second.size != vb[i].second.size) return null
    }
    return buildString {
        for (i in va.indices) {
            if (i > 0) append(' ')
            val verb = va[i].first
            val argsA = va[i].second
            val argsB = vb[i].second
            append(verb)
            for (j in argsA.indices) {
                append(' ')
                if (verb == 'A' && (j == 3 || j == 4)) {
                    val flag = if (t < 0.5) argsA[j] else argsB[j]
                    append(if (flag >= 0.5) '1' else '0')
                } else {
                    append(formatCssAnimNumber(argsA[j] + (argsB[j] - argsA[j]) * t))
                }
            }
        }
    }
}

private val cssPathTokenRegex = Regex("[MmLlHhVvCcSsQqTtAaZz]|[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?")

private fun parseSmilNormalizedPathForCss(data: String): List<Pair<Char, DoubleArray>>? {
    val tokens = cssPathTokenRegex.findAll(data).map { it.value }.toList()
    if (tokens.isEmpty()) return null
    val firstChar = tokens[0][0]
    if (firstChar != 'M' && firstChar != 'm') return null
    val result = ArrayList<Pair<Char, DoubleArray>>()
    var idx = 0
    var cmd = ' '
    var curX = 0.0; var curY = 0.0; var startX = 0.0; var startY = 0.0
    var prevCtrlX = 0.0; var prevCtrlY = 0.0; var prevOp = ' '
    fun nextNum(): Double? {
        if (idx >= tokens.size) return null
        val t = tokens[idx]
        if (t.length == 1 && t[0].isLetter()) return null
        val v = t.toDoubleOrNull() ?: return null
        idx++
        return v.takeIf(Double::isFinite)
    }
    while (idx < tokens.size) {
        val tok = tokens[idx]
        if (tok.length == 1 && tok[0].isLetter()) { cmd = tok[0]; idx++ } else if (cmd == ' ') return null
        val rel = cmd.isLowerCase()
        when (cmd.uppercaseChar()) {
            'M' -> {
                var x = nextNum() ?: return null; var y = nextNum() ?: return null
                if (rel) { x += curX; y += curY }
                curX = x; curY = y; startX = x; startY = y
                result.add('M' to doubleArrayOf(x, y))
                cmd = if (rel) 'l' else 'L'; prevOp = 'M'
            }
            'L' -> {
                var x = nextNum() ?: return null; var y = nextNum() ?: return null
                if (rel) { x += curX; y += curY }
                curX = x; curY = y
                result.add('L' to doubleArrayOf(x, y)); prevOp = 'L'
            }
            'H' -> {
                var x = nextNum() ?: return null
                if (rel) x += curX; curX = x
                result.add('L' to doubleArrayOf(curX, curY)); prevOp = 'L'
            }
            'V' -> {
                var y = nextNum() ?: return null
                if (rel) y += curY; curY = y
                result.add('L' to doubleArrayOf(curX, curY)); prevOp = 'L'
            }
            'C' -> {
                var x1 = nextNum() ?: return null; var y1 = nextNum() ?: return null
                var x2 = nextNum() ?: return null; var y2 = nextNum() ?: return null
                var x = nextNum() ?: return null; var y = nextNum() ?: return null
                if (rel) { x1 += curX; y1 += curY; x2 += curX; y2 += curY; x += curX; y += curY }
                prevCtrlX = x2; prevCtrlY = y2; curX = x; curY = y
                result.add('C' to doubleArrayOf(x1, y1, x2, y2, x, y)); prevOp = 'C'
            }
            'S' -> {
                val x1 = if (prevOp == 'C') 2.0 * curX - prevCtrlX else curX
                val y1 = if (prevOp == 'C') 2.0 * curY - prevCtrlY else curY
                var x2 = nextNum() ?: return null; var y2 = nextNum() ?: return null
                var x = nextNum() ?: return null; var y = nextNum() ?: return null
                if (rel) { x2 += curX; y2 += curY; x += curX; y += curY }
                prevCtrlX = x2; prevCtrlY = y2; curX = x; curY = y
                result.add('C' to doubleArrayOf(x1, y1, x2, y2, x, y)); prevOp = 'C'
            }
            'Q' -> {
                var qx = nextNum() ?: return null; var qy = nextNum() ?: return null
                var x = nextNum() ?: return null; var y = nextNum() ?: return null
                if (rel) { qx += curX; qy += curY; x += curX; y += curY }
                prevCtrlX = qx; prevCtrlY = qy; curX = x; curY = y
                result.add('Q' to doubleArrayOf(qx, qy, x, y)); prevOp = 'Q'
            }
            'T' -> {
                val qx = if (prevOp == 'Q') 2.0 * curX - prevCtrlX else curX
                val qy = if (prevOp == 'Q') 2.0 * curY - prevCtrlY else curY
                var x = nextNum() ?: return null; var y = nextNum() ?: return null
                if (rel) { x += curX; y += curY }
                prevCtrlX = qx; prevCtrlY = qy; curX = x; curY = y
                result.add('Q' to doubleArrayOf(qx, qy, x, y)); prevOp = 'Q'
            }
            'A' -> {
                val rx = nextNum() ?: return null; val ry = nextNum() ?: return null; val rot = nextNum() ?: return null
                val large = nextNum() ?: return null; val sweep = nextNum() ?: return null
                var x = nextNum() ?: return null; var y = nextNum() ?: return null
                if (rel) { x += curX; y += curY }
                curX = x; curY = y
                result.add('A' to doubleArrayOf(rx, ry, rot, large, sweep, x, y)); prevOp = 'A'
            }
            'Z' -> {
                curX = startX; curY = startY
                result.add('Z' to DoubleArray(0))
                cmd = ' '; prevOp = 'Z'
            }
            else -> return null
        }
        if (result.size > 4096) return null
    }
    return result.takeIf { it.isNotEmpty() }
}

private fun lerpCssArgbColor(ca: Int, cb: Int, t: Double): String {
    // Premultiplied sRGB interpolation per CSS Color 4 / CSS Transitions
    val aa = Color.alpha(ca) / 255.0
    val ab = Color.alpha(cb) / 255.0
    val ra = Color.red(ca) * aa
    val ga = Color.green(ca) * aa
    val ba = Color.blue(ca) * aa
    val rb = Color.red(cb) * ab
    val gb = Color.green(cb) * ab
    val bb = Color.blue(cb) * ab

    val aOut = (aa + (ab - aa) * t).coerceIn(0.0, 1.0)
    if (aOut <= 1e-5) return "rgba(0, 0, 0, 0)"
    val rOut = ((ra + (rb - ra) * t) / aOut).roundToInt().coerceIn(0, 255)
    val gOut = ((ga + (gb - ga) * t) / aOut).roundToInt().coerceIn(0, 255)
    val bOut = ((ba + (bb - ba) * t) / aOut).roundToInt().coerceIn(0, 255)
    return if (aOut >= 0.999) "rgb($rOut, $gOut, $bOut)" else "rgba($rOut, $gOut, $bOut, ${formatCssAnimNumber(aOut)})"
}

// --- CSS Transform & Individual Transform Interpolation ---

private class ParsedTransformFn(val canonicalKind: String, val rawName: String, val args: List<String>)

private fun parseCssTransformFunctions(raw: String): List<ParsedTransformFn>? {
    if (raw.equals("none", ignoreCase = true) || raw.isBlank()) return emptyList()
    val cursor = CssCursor(raw)
    val fns = ArrayList<ParsedTransformFn>()
    while (true) {
        cursor.skipSpace()
        if (cursor.ended) break
        val name = cursor.name() ?: return null
        cursor.skipSpace()
        if (cursor.take() != '(') return null
        val body = cursor.until(")")
        if (cursor.take() != ')') return null
        val args = body.trim().split(Regex("(?:\\s*,\\s*|\\s+)")).filter(String::isNotEmpty)
        val kind = when (name.lowercase()) {
            "translate", "translatex", "translatey" -> "translate2d"
            "scale", "scalex", "scaley" -> "scale2d"
            "rotate", "rotatez" -> "rotate2d"
            "skewx" -> "skewx"
            "skewy" -> "skewy"
            "skew" -> "skew"
            "matrix" -> "matrix"
            else -> return null
        }
        fns.add(ParsedTransformFn(kind, name.lowercase(), args))
    }
    return fns
}

private fun identityTransformFn(template: ParsedTransformFn): ParsedTransformFn = when (template.canonicalKind) {
    "translate2d" -> ParsedTransformFn("translate2d", "translate", listOf("0px", "0px"))
    "scale2d" -> ParsedTransformFn("scale2d", "scale", listOf("1", "1"))
    "rotate2d" -> ParsedTransformFn("rotate2d", "rotate", listOf("0deg"))
    "skewx" -> ParsedTransformFn("skewx", "skewx", listOf("0deg"))
    "skewy" -> ParsedTransformFn("skewy", "skewy", listOf("0deg"))
    "skew" -> ParsedTransformFn("skew", "skew", listOf("0deg", "0deg"))
    else -> ParsedTransformFn("matrix", "matrix", listOf("1", "0", "0", "1", "0", "0"))
}

private fun normalizeTransformFnArgs(fn: ParsedTransformFn): List<String>? = when (fn.rawName) {
    "translate" -> when (fn.args.size) {
        1 -> listOf(fn.args[0], "0px")
        2 -> fn.args
        else -> null
    }
    "translatex" -> if (fn.args.size == 1) listOf(fn.args[0], "0px") else null
    "translatey" -> if (fn.args.size == 1) listOf("0px", fn.args[0]) else null
    "scale" -> when (fn.args.size) {
        1 -> listOf(fn.args[0], fn.args[0])
        2 -> fn.args
        else -> null
    }
    "scalex" -> if (fn.args.size == 1) listOf(fn.args[0], "1") else null
    "scaley" -> if (fn.args.size == 1) listOf("1", fn.args[0]) else null
    "rotate", "rotatez" -> if (fn.args.size == 1) listOf(fn.args[0]) else null
    "skewx", "skewy" -> if (fn.args.size == 1) listOf(fn.args[0]) else null
    "skew" -> when (fn.args.size) {
        1 -> listOf(fn.args[0], "0deg")
        2 -> fn.args
        else -> null
    }
    else -> null
}

private fun lerpAngleTokensDeg(a: String, b: String, t: Double): String? {
    fun deg(tok: String): Double? {
        if (tok == "0") return 0.0
        return cssAngleDegrees(tok.lowercase(), normalize = false)
    }
    val da = deg(a) ?: return null
    val db = deg(b) ?: return null
    return "${formatCssAnimNumber(da + (db - da) * t)}deg"
}

private fun lerpScaleToken(a: String, b: String, t: Double): String? {
    fun num(tok: String): Double? =
        if (tok.endsWith('%')) cssNumericValue(tok.dropLast(1))?.div(100.0) else cssNumericValue(tok)
    val na = num(a) ?: return null
    val nb = num(b) ?: return null
    return formatCssAnimNumber(na + (nb - na) * t)
}

private fun interpolateCssTransformProperty(
    a: String,
    b: String,
    t: Double,
    fontSize: Float,
    viewport: SvgViewport?,
): String? {
    val listA = parseCssTransformFunctions(a)
    val listB = parseCssTransformFunctions(b)
    if (listA != null && listB != null && (listA.isNotEmpty() || listB.isNotEmpty())) {
        val maxLen = maxOf(listA.size, listB.size)
        val prefixMatches = (0 until minOf(listA.size, listB.size)).all { listA[it].canonicalKind == listB[it].canonicalKind }
        if (prefixMatches) {
            val out = ArrayList<String>(maxLen)
            var ok = true
            for (i in 0 until maxLen) {
                val fa = listA.getOrNull(i) ?: identityTransformFn(listB[i])
                val fb = listB.getOrNull(i) ?: identityTransformFn(listA[i])
                val argsA = normalizeTransformFnArgs(fa)
                val argsB = normalizeTransformFnArgs(fb)
                if (argsA == null || argsB == null) { ok = false; break }
                val interpolatedFn = when (fa.canonicalKind) {
                    "translate2d" -> {
                        val x = interpolateSharedCssValue("x", argsA[0], argsB[0], t, fontSize, viewport)
                        val y = interpolateSharedCssValue("y", argsA[1], argsB[1], t, fontSize, viewport)
                        if (x != null && y != null) "translate($x, $y)" else null
                    }
                    "scale2d" -> {
                        val sx = lerpScaleToken(argsA[0], argsB[0], t)
                        val sy = lerpScaleToken(argsA[1], argsB[1], t)
                        if (sx != null && sy != null) "scale($sx, $sy)" else null
                    }
                    "rotate2d" -> lerpAngleTokensDeg(argsA[0], argsB[0], t)?.let { "rotate($it)" }
                    "skewx" -> lerpAngleTokensDeg(argsA[0], argsB[0], t)?.let { "skewX($it)" }
                    "skewy" -> lerpAngleTokensDeg(argsA[0], argsB[0], t)?.let { "skewY($it)" }
                    "skew" -> {
                        val ax = lerpAngleTokensDeg(argsA[0], argsB[0], t)
                        val ay = lerpAngleTokensDeg(argsA[1], argsB[1], t)
                        if (ax != null && ay != null) "skew($ax, $ay)" else null
                    }
                    else -> null
                }
                if (interpolatedFn == null) { ok = false; break }
                out.add(interpolatedFn)
            }
            if (ok) return out.joinToString(" ")
        }
    }

    // Fallback: CSS Transforms 1 §10 2D matrix polar/QR decomposition!
    if ('%' in a || '%' in b) return null
    val vp = viewport ?: SvgViewport(100f, 100f)
    val matA = try { if (a.equals("none", true)) Matrix() else svgTransform(a, fontSize, 0f, vp) { 0f } } catch (_: Exception) { return null }
    val matB = try { if (b.equals("none", true)) Matrix() else svgTransform(b, fontSize, 0f, vp) { 0f } } catch (_: Exception) { return null }
    return decomposeAndLerp2dMatrix(matA, matB, t)
}

private fun decomposeAndLerp2dMatrix(matA: Matrix, matB: Matrix, t: Double): String? {
    val va = FloatArray(9).also(matA::getValues)
    val vb = FloatArray(9).also(matB::getValues)
    if (va[6] != 0f || va[7] != 0f || vb[6] != 0f || vb[7] != 0f) return null

    class Decomposed2D(val tx: Double, val ty: Double, var sx: Double, var sy: Double, var angleRad: Double, var m11: Double, var m12: Double, var m21: Double, var m22: Double)

    fun decompose(v: FloatArray): Decomposed2D? {
        // Matrix values: [scaleX(m00), skewX(m01), transX(m02), skewY(m10), scaleY(m11), transY(m12), ...]
        // Column vectors in CSS [a, b, c, d, e, f]: a=v[0], b=v[3], c=v[1], d=v[4], e=v[2], f=v[5]
        var row0x = v[0].toDouble()
        var row0y = v[3].toDouble()
        var row1x = v[1].toDouble()
        var row1y = v[4].toDouble()
        val rawDet = row0x * row1y - row0y * row1x
        // CSS Transforms 1 §10: non-invertible (singular) matrices fall back to discrete interpolation.
        if (!rawDet.isFinite() || abs(rawDet) < 1e-9) return null
        var sx = hypot(row0x, row0y)
        if (sx < 1e-9) return null
        row0x /= sx; row0y /= sx
        var skew = row0x * row1x + row0y * row1y
        row1x -= row0x * skew
        row1y -= row0y * skew
        var sy = hypot(row1x, row1y)
        if (sy < 1e-9) return null
        row1x /= sy; row1y /= sy; skew /= sy
        val det = row0x * row1y - row0y * row1x
        if (det < 0.0) {
            // Flip the axis with negative diagonal preference (keeps scale(1, -1) at angle 0).
            if (row0x >= 0.0 && row1y < 0.0) {
                sy = -sy
                row1x = -row1x; row1y = -row1y
                skew = -skew
            } else {
                sx = -sx
                row0x = -row0x; row0y = -row0y
                skew = -skew
            }
        }
        val angle = atan2(row0y, row0x)
        val c = cos(-angle); val s = sin(-angle)
        // Remainder 2x2 after removing rotation
        val r11 = c * row0x - s * row0y
        val r21 = s * row0x + c * row0y
        val r12 = c * (row1x + row0x * skew) - s * (row1y + row0y * skew)
        val r22 = s * (row1x + row0x * skew) + c * (row1y + row0y * skew)
        return Decomposed2D(v[2].toDouble(), v[5].toDouble(), sx, sy, angle, r11, r12, r21, r22)
    }

    val da = decompose(va) ?: return null
    val db = decompose(vb) ?: return null
    if ((da.sx < 0.0 && db.sy < 0.0) || (da.sy < 0.0 && db.sx < 0.0)) {
        da.sx = -da.sx; da.sy = -da.sy
        da.angleRad += if (da.angleRad < 0) PI else -PI
    }
    var diff = db.angleRad - da.angleRad
    while (diff > PI) diff -= 2.0 * PI
    while (diff < -PI) diff += 2.0 * PI

    val tx = da.tx + (db.tx - da.tx) * t
    val ty = da.ty + (db.ty - da.ty) * t
    val sx = da.sx + (db.sx - da.sx) * t
    val sy = da.sy + (db.sy - da.sy) * t
    val ang = da.angleRad + diff * t
    val m11 = da.m11 + (db.m11 - da.m11) * t
    val m12 = da.m12 + (db.m12 - da.m12) * t
    val m21 = da.m21 + (db.m21 - da.m21) * t
    val m22 = da.m22 + (db.m22 - da.m22) * t

    val c = cos(ang); val s = sin(ang)
    // Recompose R(ang) * M * Scale(sx, sy)
    val col0x = (c * m11 - s * m21) * sx
    val col0y = (s * m11 + c * m21) * sx
    val col1x = (c * m12 - s * m22) * sy
    val col1y = (s * m12 + c * m22) * sy
    return "matrix(${formatCssAnimNumber(col0x)}, ${formatCssAnimNumber(col0y)}, ${formatCssAnimNumber(col1x)}, ${formatCssAnimNumber(col1y)}, ${formatCssAnimNumber(tx)}, ${formatCssAnimNumber(ty)})"
}

private fun interpolateIndividualTransformProperty(
    prop: String,
    a: String,
    b: String,
    t: Double,
    fontSize: Float,
    viewport: SvgViewport?,
): String? = when (prop) {
    "translate" -> {
        fun parts(s: String): List<String>? {
            if (s.equals("none", true)) return listOf("0px", "0px")
            val toks = s.split(Regex("\\s+")).filter(String::isNotEmpty)
            return when (toks.size) {
                1 -> listOf(toks[0], "0px")
                2 -> toks
                else -> null
            }
        }
        val pa = parts(a) ?: return null
        val pb = parts(b) ?: return null
        val x = interpolateSharedCssValue("x", pa[0], pb[0], t, fontSize, viewport) ?: return null
        val y = interpolateSharedCssValue("y", pa[1], pb[1], t, fontSize, viewport) ?: return null
        "$x $y"
    }
    "scale" -> {
        fun parts(s: String): List<String>? {
            if (s.equals("none", true)) return listOf("1", "1")
            val toks = s.split(Regex("\\s+")).filter(String::isNotEmpty)
            return when (toks.size) {
                1 -> listOf(toks[0], toks[0])
                2 -> toks
                else -> null
            }
        }
        val pa = parts(a) ?: return null
        val pb = parts(b) ?: return null
        val sx = lerpScaleToken(pa[0], pb[0], t) ?: return null
        val sy = lerpScaleToken(pa[1], pb[1], t) ?: return null
        "$sx $sy"
    }
    "rotate" -> {
        val ra = if (a.equals("none", true)) "0deg" else a
        val rb = if (b.equals("none", true)) "0deg" else b
        lerpAngleTokensDeg(ra, rb, t)
    }
    else -> null
}

// --- CSS `filter` Function List Interpolation ---

private class ParsedCssFilterItem(val fn: String, val arg: String)

private fun parseAnimCssFilterItems(raw: String): List<ParsedCssFilterItem>? {
    if (raw.equals("none", true)) return emptyList()
    val cursor = CssCursor(raw)
    val items = ArrayList<ParsedCssFilterItem>()
    while (!cursor.ended) {
        cursor.skipSpace()
        if (cursor.ended) break
        val fn = cursor.name()?.lowercase() ?: return null
        if (fn == "url") return null
        if (cursor.take() != '(') return null
        val arg = cursor.until(")").trim()
        if (cursor.take() != ')') return null
        items.add(ParsedCssFilterItem(fn, arg))
    }
    return items
}

private fun defaultFilterIdentityArg(fn: String): String? = when (fn) {
    "blur" -> "0px"
    "brightness", "contrast", "saturate", "opacity" -> "1"
    "grayscale", "invert", "sepia" -> "0"
    "hue-rotate" -> "0deg"
    "drop-shadow" -> "0px 0px 0px rgba(0, 0, 0, 0)"
    else -> null
}

private fun defaultFilterOmittedArg(fn: String): String? = when (fn) {
    "blur" -> "0px"
    "brightness", "contrast", "saturate", "opacity", "grayscale", "invert", "sepia" -> "1"
    "hue-rotate" -> "0deg"
    else -> null
}

private val unitClampedFilters = setOf("grayscale", "invert", "sepia", "opacity")

private fun interpolateCssFilterProperty(
    a: String,
    b: String,
    t: Double,
    fontSize: Float,
    viewport: SvgViewport?,
): String? {
    val listA = parseAnimCssFilterItems(a) ?: return null
    val listB = parseAnimCssFilterItems(b) ?: return null
    if (listA.isEmpty() && listB.isEmpty()) return "none"
    val minLen = minOf(listA.size, listB.size)
    for (i in 0 until minLen) if (listA[i].fn != listB[i].fn) return null
    val maxLen = maxOf(listA.size, listB.size)
    val out = ArrayList<String>(maxLen)
    for (i in 0 until maxLen) {
        val fn = listA.getOrNull(i)?.fn ?: listB[i].fn
        val idArg = defaultFilterIdentityArg(fn) ?: return null
        val omittedArg = defaultFilterOmittedArg(fn) ?: idArg
        val itemA = listA.getOrNull(i)
        val itemB = listB.getOrNull(i)
        val argA = if (itemA == null) idArg else itemA.arg.ifEmpty { omittedArg }
        val argB = if (itemB == null) idArg else itemB.arg.ifEmpty { omittedArg }
        val lerpedArg = when (fn) {
            "blur" -> interpolateSharedCssValue("x", argA, argB, t, fontSize, viewport)?.let {
                if (it.startsWith('-')) "0px" else it
            }
            "hue-rotate" -> lerpAngleTokensDeg(argA, argB, t)
            "brightness", "contrast", "saturate", "opacity", "grayscale", "invert", "sepia" -> {
                var na = if (argA.endsWith('%')) cssNumericValue(argA.dropLast(1))?.div(100.0) else cssNumericValue(argA)
                var nb = if (argB.endsWith('%')) cssNumericValue(argB.dropLast(1))?.div(100.0) else cssNumericValue(argB)
                if (na != null && nb != null) {
                    if (fn in unitClampedFilters) {
                        na = na.coerceIn(0.0, 1.0)
                        nb = nb.coerceIn(0.0, 1.0)
                    } else {
                        na = na.coerceAtLeast(0.0)
                        nb = nb.coerceAtLeast(0.0)
                    }
                    val v = (na + (nb - na) * t).let { if (fn in unitClampedFilters) it.coerceIn(0.0, 1.0) else it.coerceAtLeast(0.0) }
                    formatCssAnimNumber(v)
                } else null
            }
            else -> null
        } ?: return null
        out.add("$fn($lerpedArg)")
    }
    return out.joinToString(" ")
}

internal fun formatCssAnimNumber(value: Double): String {
    if (!value.isFinite()) return "0"
    val rounded = value.roundToLong()
    if (abs(value - rounded.toDouble()) < 1e-6) return rounded.toString()
    return value.toFloat().toString()
}

internal fun formatCssAnimNumber(value: Float): String = formatCssAnimNumber(value.toDouble())
