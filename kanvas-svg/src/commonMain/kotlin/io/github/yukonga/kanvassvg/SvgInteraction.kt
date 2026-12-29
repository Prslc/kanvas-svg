package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Color

internal fun SvgRenderOptions.mayChangeSvgSelectors(): Boolean =
    additionalCss != null || styleSheetLoader != null || darkMode || viewport != null ||
        renderDpi != SvgRenderOptions.DEFAULT_RENDER_DPI || cssVariables.isNotEmpty() || viewBox != null ||
        fragment != null || targetId != null

internal val cssTransitionDefaults = mapOf(
    "transition-property" to "all",
    "transition-duration" to "0s",
    "transition-timing-function" to "ease",
    "transition-delay" to "0s",
)

internal val cssTransitionProperties = listOf(
    "transition-property", "transition-duration", "transition-timing-function", "transition-delay",
)

// CSS Transitions 1 does not transition the transition/animation machinery or custom properties.
private val nonTransitionableProperties = cssTransitionDefaults.keys + cssAnimationDefaults.keys + setOf(
    "display", "font-family", "xml:space", "direction", "unicode-bidi", "writing-mode",
)

internal fun validCssTransitionProperty(property: String, value: String): Boolean {
    val items = splitTopLevelCommaList(value) ?: return false
    return items.all { part ->
        when (property) {
            "transition-property" -> part.equals("none", true) && items.size == 1 ||
                part.equals("all", true) || CssCursor(part).let { cursor -> cursor.ident() != null && cursor.ended } &&
                cssWideKeyword(part) == null && !part.equals("none", true)
            "transition-duration" -> parseCssTimeSeconds(part, allowNegative = false) != null
            "transition-delay" -> parseCssTimeSeconds(part, allowNegative = true) != null
            "transition-timing-function" -> parseCssTimingFunction(part) != null
            else -> false
        }
    }
}

/** Expands the CSS Transitions 1 §2.5 `transition` shorthand. */
internal fun parseCssTransitionShorthand(value: String): Map<String, String>? {
    val layers = splitTopLevelCommaList(value) ?: return null
    val parsed = layers.map { layer ->
        var property: String? = null
        var duration: String? = null
        var delay: String? = null
        var timing: String? = null
        for (token in tokenizeCssTransitionLayer(layer) ?: return null) {
            when {
                duration == null && parseCssTimeSeconds(token, allowNegative = false) != null -> duration = token
                duration != null && delay == null && parseCssTimeSeconds(token, allowNegative = true) != null -> delay = token
                timing == null && parseCssTimingFunction(token) != null -> timing = token
                property == null && validCssTransitionProperty("transition-property", token) -> property = token
                else -> return null
            }
        }
        // `none` is valid only as the sole layer.
        if (property.equals("none", true) && layers.size > 1) return null
        mapOf(
            "transition-property" to (property ?: "all"),
            "transition-duration" to (duration ?: "0s"),
            "transition-timing-function" to (timing ?: "ease"),
            "transition-delay" to (delay ?: "0s"),
        )
    }
    return cssTransitionProperties.associateWith { property -> parsed.joinToString(", ") { it.getValue(property) } }
}

private fun tokenizeCssTransitionLayer(layer: String): List<String>? {
    val tokens = ArrayList<String>(4)
    val cursor = CssCursor(layer)
    while (true) {
        cursor.skipSpace()
        if (cursor.ended) return tokens
        if (tokens.size == 4) return null
        val token = cursor.until(" \t\r\n\u000c")
        if (token.isEmpty()) return null
        tokens.add(token)
    }
}

internal class CssTransitionRecord(
    val node: SvgNode,
    val property: String,
    val from: String,
    val to: String,
    val startMillis: Double,
    val durationMillis: Double,
    val timing: CssTimingFunction,
    val reversingStart: String,
    val reversingShorteningFactor: Double,
) {
    val endMillis = kotlin.math.ceil(svgSnapInteger(startMillis + durationMillis)).toLong()

    fun progress(wallMillis: Long): Double =
        if (durationMillis <= 0.0) 1.0 else ((wallMillis - startMillis) / durationMillis).coerceIn(0.0, 1.0)

    /** Returns the before-change value during a positive delay, then the eased interpolation. */
    fun sample(
        wallMillis: Long,
        fontSize: Float,
        viewport: SvgViewport?,
        currentColor: Int = Color.BLACK,
        darkMode: Boolean = false,
    ): String {
        if (wallMillis < startMillis) return from
        val eased = timing.evaluate(progress(wallMillis))
        return interpolateCssPropertyValue(property, from, to, eased, fontSize, viewport, currentColor, darkMode)
    }
}

internal class SvgPointerChange(val timeMillis: Long, val hovered: Set<SvgNode>, val active: Set<SvgNode>)

/**
 * An immutable snapshot of pointer state, declarative event triggers, and running CSS transitions,
 * produced by [SvgAnimationController] and applied through [SvgRenderOptions.Builder.interactionState].
 * The same snapshot may be reused for many frames; snapshots compare by identity.
 */
public class SvgInteractionState internal constructor(
    internal val hovered: Set<SvgNode>,
    internal val active: Set<SvgNode>,
    internal val events: List<SmilEventTrigger>,
    internal val transitions: List<CssTransitionRecord>,
    internal val wallMillis: Long,
    internal val cssClocks: CssAnimationClocks? = null,
    internal val cssSample: CssAnimationSample? = null,
    private val pointerChanges: List<SvgPointerChange> = emptyList(),
) {
    internal val hasTransitions: Boolean get() = transitions.isNotEmpty()
    internal val hasActiveInteraction: Boolean
        get() = hovered.isNotEmpty() || active.isNotEmpty() || events.isNotEmpty() || transitions.isNotEmpty() ||
            !cssClocks.isNullOrEmpty() || cssSample != null || pointerChanges.isNotEmpty()

    // A frozen SMIL value resolves selectors at its own sampling instant, not at the next redraw.
    internal fun atDocumentTime(timeMillis: Double): SvgInteractionState {
        if (pointerChanges.isEmpty() || pointerChanges.last().timeMillis <= timeMillis) return this
        val change = pointerChanges.lastOrNull { it.timeMillis <= timeMillis } ?: return Empty
        return SvgInteractionState(change.hovered, change.active, emptyList(), emptyList(), 0L)
    }

    internal fun withCss(
        clocks: CssAnimationClocks?, sample: CssAnimationSample? = null,
        records: List<CssTransitionRecord> = transitions,
    ): SvgInteractionState =
        if (transitions === records && cssSample === sample && (cssClocks === clocks || cssClocks.isNullOrEmpty() && clocks.isNullOrEmpty())) this
        else SvgInteractionState(hovered, active, events, records, wallMillis, clocks, sample, pointerChanges)

    internal fun transitionValues(
        node: SvgNode,
        fontSize: Float,
        viewport: SvgViewport?,
        currentColor: Int = Color.BLACK,
        darkMode: Boolean = false,
    ): Map<String, String>? {
        var values: LinkedHashMap<String, String>? = null
        for (record in transitions) {
            if (record.node !== node) continue
            val value = record.sample(wallMillis, fontSize, viewport, currentColor, darkMode)
            (values ?: LinkedHashMap<String, String>().also { values = it })[record.property] = value
        }
        return values
    }

    override fun toString(): String =
        "SvgInteractionState(hovered=${hovered.size}, active=${active.size}, events=${events.size}, transitions=${transitions.size})"

    internal companion object {
        val Empty = SvgInteractionState(emptySet(), emptySet(), emptyList(), emptyList(), 0L)
    }
}

/** One style sample. The intrinsic sizing pass and both transition endpoints share only this sample's resources. */
internal class SvgInteractionStyles(
    document: ParsedSvgDocument,
    private val options: SvgRenderOptions,
    private val timeMillis: Long,
    state: SvgInteractionState,
    loader: SvgStyleSheetLoader? = options.styleSheetLoader,
) {
    private val svg = document.svgDocument
    private val view = resolveEffectiveView(svg, options.fragment, options.viewBox, options.preserveAspectRatio, options.targetId)
    private val sheets = if (loader != null || options.additionalCss != null) {
        SvgStyleSheets(svg.styleSheetLinks, loader?.let { it::load }, options.additionalCss, document.maxBytes)
    } else null
    private val defaultColor = options.currentColor.toCssColorString()
    val viewport: SvgViewport
    val current: SvgStyles

    init {
        val explicit = options.viewport?.let {
            require(it.width <= options.maxLayoutSide && it.height <= options.maxLayoutSide) { "SVG viewport exceeds limits" }
            SvgViewport(it.width.toFloat(), it.height.toFloat(), dpi = options.renderDpi)
        }
        val initial = styles(state, explicit)
        viewport = explicit ?: svgIntrinsicViewport(
            initial.resolve(svg.root), svg.root["viewBox"], document.input, view, options.renderDpi,
        )
        if (explicit == null) {
            require(viewport.width >= 1f && viewport.width <= options.maxLayoutSide &&
                viewport.height >= 1f && viewport.height <= options.maxLayoutSide) { "SVG layout size is out of range" }
        }
        current = when {
            explicit != null -> initial
            initial.hasViewportMediaQueries -> styles(state, viewport)
            else -> initial.also { it.updateViewport(viewport) }
        }
    }

    fun styles(state: SvgInteractionState, viewport: SvgViewport? = this.viewport): SvgStyles = SvgStyles(
        svg.root, target = view?.target, mediaViewport = viewport, darkMode = options.darkMode, styleSheets = sheets,
        defaultFontFamily = options.defaultFontFamily, defaultColor = defaultColor, detachedSubtrees = svg.detachedSubtrees,
        rootCssVariables = options.cssVariables, animationTimeMillis = timeMillis, interaction = state, ownerDocument = svg,
    )
}

/** The topmost SVG element under a point, per SVG 2 §15.6 `pointer-events` rules. */
public class SvgHitResult internal constructor(
    /** The `id` of the hit element itself, or null when it has none. */
    public val elementId: String?,
    /** IDs of the hit element and its ancestors that have one, innermost first. */
    public val elementIds: List<String>,
    /** The `href` of the innermost enclosing `<a>` element, or null. */
    public val href: String?,
    internal val chain: List<SvgNode>,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is SvgHitResult && elementId == other.elementId &&
            elementIds == other.elementIds && href == other.href

    override fun hashCode(): Int = 31 * (31 * elementId.hashCode() + elementIds.hashCode()) + href.hashCode()

    override fun toString(): String = "SvgHitResult(elementId=$elementId, elementIds=$elementIds, href=$href)"

    internal companion object {
        fun of(chain: List<SvgNode>, overrideHref: String? = null): SvgHitResult {
            fun id(node: SvgNode) = node["id"] ?: node["xml:id"]
            return SvgHitResult(
                elementId = chain.firstOrNull()?.let(::id),
                elementIds = chain.mapNotNull(::id),
                href = overrideHref ?: chain.firstOrNull { it.name == "a" }?.get("href")?.takeIf(String::isNotEmpty),
                chain = chain,
            )
        }
    }
}

/**
 * Computes CSS Transitions 1 §3 transitions between the before-change and after-change styles of every element.
 * [running] transitions on the same property are replaced, starting from their current value.
 */
internal fun startCssTransitions(
    root: SvgNode,
    before: (SvgNode) -> SvgStyle,
    after: (SvgNode) -> SvgStyle,
    running: List<CssTransitionRecord>,
    wallMillis: Long,
    viewport: SvgViewport?,
    darkMode: Boolean = false,
    maxRecords: Int = 512,
): List<CssTransitionRecord> {
    val byKey = HashMap<Pair<SvgNode, String>, CssTransitionRecord>()
    for (record in running) {
        if (record.endMillis > wallMillis) byKey[record.node to record.property] = record
    }
    fun visit(node: SvgNode) {
        if (node.name == "#text") return
        val next = after(node)
        if (next["display"] == "none") {
            byKey.keys.removeAll { it.first === node }
            // Do not keep transitions inside a display: none subtree either.
            fun clearSubtree(n: SvgNode) {
                for (c in n.children) {
                    if (c.name != "#text") {
                        byKey.keys.removeAll { it.first === c }
                        clearSubtree(c)
                    }
                }
            }
            clearSubtree(node)
            return
        }
        val properties = next["transition-property"]?.let(::splitTopLevelCommaList)
        if (properties == null || (properties.size == 1 && properties[0].equals("none", true))) {
            byKey.keys.removeAll { it.first === node }
        } else {
            fun list(property: String) = next[property]?.let(::splitTopLevelCommaList)
                ?: listOf(requireNotNull(cssTransitionDefaults[property]))
            val durations = list("transition-duration")
            val delays = list("transition-delay")
            val timings = list("transition-timing-function")

            // Fast path: check if any layer has combined duration (max(duration, 0) + delay) > 0 before resolving `before`.
            val maxDelayMillis = 86_400_000.0 * 365.0
            fun layerTiming(index: Int): Triple<Double, Double, CssTimingFunction> {
                val dur = cssTimeMillis(durations[index % durations.size], false).coerceAtMost(maxDelayMillis)
                val del = cssTimeMillis(delays[index % delays.size], true).coerceIn(-maxDelayMillis, maxDelayMillis)
                val tim = parseCssTimingFunction(timings[index % timings.size]) ?: CssTimingFunction.Ease
                return Triple(dur, del, tim)
            }

            val hasPositiveLayer = properties.indices.any { idx ->
                val (dur, del, _) = layerTiming(idx)
                cssCombinedMillis(dur, del) > 0.0
            }
            if (!hasPositiveLayer) {
                byKey.keys.removeAll { it.first === node }
            } else {
                val previous = before(node)
                val fontSize = svgLength(next["font-size"], 16f, 16f)
                val currentColor = next["color"]?.let { svgColor(it, Color.BLACK, darkMode) } ?: Color.BLACK
                // CSS Transitions 1 §2.1: the last matching entry wins for a property listed more than once.
                val candidates = LinkedHashMap<String, Int>()
                for ((index, raw) in properties.withIndex()) {
                    val name = raw.trim().lowercase()
                    if (name == "all") {
                        for (property in transitionCandidates(previous, next)) candidates[property] = index
                        // An unrelated pointer change does not remove an already-matching transition.
                        for ((owner, property) in byKey.keys) if (owner === node) candidates[property] = index
                    } else if (name !in nonTransitionableProperties) {
                        candidates[name] = index
                    }
                }
                // Cancel running transitions on properties no longer listed in `transition-property`.
                byKey.keys.removeAll { (n, prop) -> n === node && prop !in candidates }
                for ((property, index) in candidates) {
                    if (byKey.size >= maxRecords) break
                    val key = node to property
                    val (rawDuration, rawDelay, timing) = layerTiming(index)
                    // CSS Transitions 1 §3: combined duration = max(duration, 0s) + delay.
                    if (cssCombinedMillis(rawDuration, rawDelay) <= 0.0) {
                        byKey.remove(key)
                        continue
                    }
                    val existing = byKey[key]
                    val current = existing?.sample(wallMillis, fontSize, viewport, currentColor, darkMode)
                        ?: previous[property]
                        ?: defaultTransitionEndpoint(property)
                        ?: continue
                    val target = next[property] ?: defaultTransitionEndpoint(property) ?: continue
                    if (existing != null && areCssTransitionValuesEquivalent(property, existing.to, target, fontSize, viewport, currentColor, darkMode)) continue
                    if (areCssTransitionValuesEquivalent(property, current, target, fontSize, viewport, currentColor, darkMode)) {
                        byKey.remove(key)
                        continue
                    }
                    // Only interpolable values transition; discrete properties return null.
                    if (interpolateCssPropertyValueOrNull(property, current, target, 0.5, fontSize, viewport, currentColor, darkMode) == null) {
                        byKey.remove(key)
                        continue
                    }
                    var duration = rawDuration
                    var delay = rawDelay
                    var reversingStart = current
                    var shortening = 1.0
                    // CSS Transitions 1 §3.1: reversing an interrupted transition shortens it proportionally.
                    if (existing != null && areCssTransitionValuesEquivalent(property, target, existing.reversingStart, fontSize, viewport, currentColor, darkMode)) {
                        val portion = existing.timing.evaluate(existing.progress(wallMillis))
                        shortening = kotlin.math.abs(
                            portion * existing.reversingShorteningFactor + (1.0 - existing.reversingShorteningFactor),
                        ).coerceIn(0.0, 1.0)
                        duration *= shortening
                        if (delay < 0.0) delay *= shortening
                        reversingStart = existing.to
                    }
                    if (cssCombinedMillis(duration, delay) <= 0.0) {
                        byKey.remove(key)
                        continue
                    }
                    byKey[key] = CssTransitionRecord(
                        node, property, current, target, wallMillis + delay, duration, timing, reversingStart, shortening,
                    )
                }
            }
        }
        for (child in node.children) visit(child)
    }
    visit(root)
    return byKey.values.toList()
}

private fun defaultTransitionEndpoint(property: String): String? = when (property) {
    "rx", "ry" -> "0px"
    "transform-origin" -> "0px 0px"
    else -> null
}

private fun areCssTransitionValuesEquivalent(
    property: String,
    a: String,
    b: String,
    fontSize: Float,
    viewport: SvgViewport?,
    currentColor: Int = Color.BLACK,
    darkMode: Boolean = false,
): Boolean {
    val ta = a.trim()
    val tb = b.trim()
    if (ta == tb) return true
    if (property == "visibility") return ta.equals(tb, ignoreCase = true)
    if (property in setOf("fill", "stroke", "color", "stop-color", "flood-color", "lighting-color")) {
        val ca = svgColor(ta, currentColor, darkMode)
        val cb = svgColor(tb, currentColor, darkMode)
        if (ca != null && cb != null) return ca == cb
    }
    // Check identical absolute/px lengths (e.g. "0" vs "0px")
    if ('%' !in ta && '%' !in tb) {
        val la = svgLength(ta, 0f, Float.NaN, fontSize, viewport)
        val lb = svgLength(tb, 0f, Float.NaN, fontSize, viewport)
        if (la.isFinite() && lb.isFinite()) return kotlin.math.abs(la - lb) < 1e-5f
    }
    return false
}

private fun transitionCandidates(before: SvgStyle, after: SvgStyle): List<String> =
    transitionAllProperties.filter { before[it] != after[it] }

// Animatable properties checked when `transition-property: all` is used.
private val transitionAllProperties = listOf(
    "fill", "stroke", "color", "opacity", "fill-opacity", "stroke-opacity", "stroke-width", "stroke-dashoffset",
    "stroke-dasharray", "stop-color", "stop-opacity", "flood-color", "flood-opacity", "lighting-color",
    "transform", "translate", "rotate", "scale", "transform-origin", "offset-distance", "offset-rotate",
    "x", "y", "cx", "cy", "r", "rx", "ry", "width", "height", "d", "font-size", "letter-spacing", "word-spacing",
    "filter", "visibility",
)
