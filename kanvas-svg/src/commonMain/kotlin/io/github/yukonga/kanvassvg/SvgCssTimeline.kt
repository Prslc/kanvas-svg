package io.github.yukonga.kanvassvg

/** CSS Animations §3: animation identity includes the shadow-tree instance, not just the source node. */
internal data class CssAnimationTarget(val node: SvgNode, val shadow: SvgUseShadow?)

internal class CssAnimationClock(val name: String, val startMillis: Long, val heldMillis: Long?) {
    fun elapsed(timeMillis: Long): Long = heldMillis ?: (timeMillis - startMillis)

    // §4.6: hold the entire local clock, including any delay still to run.
    fun withPlayState(paused: Boolean, timeMillis: Long): CssAnimationClock = when {
        paused == (heldMillis != null) -> this
        paused -> CssAnimationClock(name, startMillis, elapsed(timeMillis))
        else -> CssAnimationClock(name, timeMillis - elapsed(timeMillis), null)
    }
}

internal typealias CssAnimationClocks = Map<CssAnimationTarget, List<CssAnimationClock?>>

// CSS Animations 1 §3: consume the last matching old name once, starting at the end of the new list.
internal fun matchCssAnimationClocks(
    old: List<CssAnimationClock?>?, names: List<String>, playStates: List<String>?,
    keyframes: Map<String, CssKeyframesRule>, timeMillis: Long, startMillis: Long,
): List<CssAnimationClock?> {
    fun paused(i: Int) = playStates != null && playStates[i % playStates.size].trim().equals("paused", true)
    if (old != null && old.size == names.size && old.indices.all { i ->
            val clock = old[i]
            clock != null && clock.name == names[i] && clock.name in keyframes && paused(i) == (clock.heldMillis != null)
        }) return old
    val result = MutableList<CssAnimationClock?>(names.size) { null }
    var used = 0L
    for (index in names.indices.reversed()) {
        val name = validCssKeyframeName(names[index]) ?: continue
        if (name !in keyframes) continue
        var clock: CssAnimationClock? = null
        if (old != null) {
            for (i in old.indices.reversed()) {
                val bit = 1L shl i // splitTopLevelCommaList limits the animation list to 64 entries.
                if (used and bit != 0L || old[i]?.name != name) continue
                clock = old[i]
                used = used or bit
                break
            }
        }
        val held = paused(index)
        result[index] = clock?.withPlayState(held, timeMillis)
            ?: CssAnimationClock(name, startMillis, if (held) 0L else null)
    }
    return result
}

/** A style change or a sample of time-dependent references, committed only after a complete traversal. */
internal class CssAnimationSample(
    private val previous: CssAnimationClocks?,
    private val timeMillis: Long,
    private val rebind: Boolean = true,
    private val previousSheets: Map<String, String?>? = null,
) {
    private val next = HashMap<CssAnimationTarget, List<CssAnimationClock?>>()
    val clocks: CssAnimationClocks get() = if (next.isEmpty()) emptyMap() else next
    var loadedSheets: Map<String, String?> = emptyMap()
        private set
    private var sheetChange = false
    private var responsive = false
    var awaitingKeyframes = false
        private set
    var resolved = false
        private set
    var endMillis: Long? = 0L
        private set
    var dynamicReferences = false
        private set
    var referenceChangeEndMillis = 0L
        private set

    fun resolve(styles: SvgStyles, sheets: Map<String, String?> = styles.loadedStyleSheets) {
        loadedSheets = sheets
        sheetChange = previousSheets != null && previousSheets != sheets
        responsive = styles.hasViewportMediaQueries
        awaitingKeyframes = responsive && !styles.hasCssAnimations
        endMillis = styles.cssAnimationSummary(this).second
        dynamicReferences = styles.hasDynamicCssReferences
        referenceChangeEndMillis = styles.cssReferenceChangeEndMillis
        resolved = true
    }

    fun prepare(styles: SvgStyles) {
        if (previousSheets == null) return resolve(styles)
        // Do not spend the real render's selector, variable or font budgets on metadata.
        try {
            val timing = styles.timingStyles()
            try {
                resolve(timing, styles.loadedStyleSheets)
            } finally {
                timing.closeFonts()
            }
        } catch (_: IllegalArgumentException) {
            // A rejected traversal must not cancel the draw or replace the last valid sample.
        }
    }

    fun clocksFor(
        node: SvgNode, shadow: SvgUseShadow?, style: SvgStyle, keyframes: Map<String, CssKeyframesRule>,
    ): List<CssAnimationClock?>? {
        val target = CssAnimationTarget(node, shadow)
        val old = if (resolved) next[target] else previous?.get(target)
        val names = style["animation-name"]?.let(::splitTopLevelCommaList) ?: return null
        val playStates = style["animation-play-state"]?.let(::splitTopLevelCommaList)
        // A newly referenced paint server already had a document-time animation. A changed
        // animation list on an existing target instead starts unmatched names at the change.
        val start = if (previous == null || !rebind && !sheetChange && old == null) 0L else timeMillis
        return matchCssAnimationClocks(old, names, playStates, keyframes, timeMillis, start)
    }

    fun unanimated(node: SvgNode, style: SvgStyle) {
        // Distinguish a media rule that adds an animation from a newly reached resource.
        if (responsive) next[CssAnimationTarget(node, style.useShadow)] = emptyList()
    }

    fun include(node: SvgNode, style: SvgStyle, keyframes: Map<String, CssKeyframesRule>): List<CssAnimationClock?>? {
        val clocks = clocksFor(node, style.useShadow, style, keyframes) ?: return null
        next[CssAnimationTarget(node, style.useShadow)] = clocks
        return clocks
    }
}

private val referenceProperties = setOf(
    "fill", "fill-opacity", "stroke", "stroke-opacity", "marker", "marker-start", "marker-mid", "marker-end",
    "filter", "clip-path", "mask", "mask-image", "stroke-width", "d", "points", "width", "height", "r", "rx", "ry",
    "markerwidth", "markerheight", "markerunits",
)

internal fun changesCssReferences(property: String, hasDefinitions: Boolean = true): Boolean =
    property == "display" || property == "opacity" || property == "href" || property.startsWith("--") ||
        hasDefinitions && property in referenceProperties

internal fun dynamicCssReferences(
    document: SvgDocument?, keyframes: Map<String, CssKeyframesRule>, viewportQueries: Boolean,
): Boolean {
    if (document == null || keyframes.isEmpty() && !viewportQueries) return false
    val hasDefinitions = document.ids.values.any { it.name in resourceElements }
    fun changesGraph(property: String): Boolean = changesCssReferences(property, hasDefinitions) ||
        viewportQueries && (property == "width" || property == "height")
    return keyframes.values.any { rule -> rule.animatedProperties.any(::changesGraph) } ||
        document.smilPlan.specs.any { it.attributeName?.lowercase()?.let(::changesGraph) == true }
}

private val paintServers = setOf("linearGradient", "radialGradient", "pattern", "solidColor")
private val resourceElements = paintServers + setOf("clipPath", "mask", "marker", "filter")

/** Follow local rendering dependencies without treating definitions as ordinary rendered children. */
internal class CssAnimationTraversal(
    private val styles: SvgStyles,
    private val document: SvgDocument?,
    private val fonts: SvgFontResources?,
    private val summary: CssAnimationTimelineSummary,
) {
    private val path = HashSet<SvgNode>()
    private val definitions = HashSet<SvgNode>()
    private var remaining = SVG_MAX_WORK
    private class Context(val style: SvgStyle, val parent: Context?)
    private var context: Context? = null

    private inline fun withContext(host: SvgStyle?, visit: () -> Unit) {
        val previous = context
        context = if (host != null) Context(host, previous) else null
        try {
            visit()
        } finally {
            context = previous
        }
    }

    private fun charge() {
        require(--remaining >= 0 && path.size < SVG_MAX_REFERENCE_DEPTH) { "SVG expansion exceeds limits" }
    }

    private fun local(href: String?): SvgNode? = svgHref(href)?.let { document?.ids?.get(it) }

    private fun href(node: SvgNode): SvgNode? = if (node.xmlBase == null) local(styles.attr(node, "href")) else null

    private fun localFont(href: String, origin: SvgNode, sheet: String?): SvgFontTarget? {
        if (origin.name != "svg" && (origin.xmlBase != null || sheet != null)) return null
        return SvgFontTarget(local(href) ?: return null, styles)
    }

    fun visit(
        node: SvgNode, parent: SvgStyle? = null, useRoot: Boolean = false,
        template: SvgUseShadow? = null, clipping: Boolean = false,
    ): Boolean {
        charge()
        if (node.name in nonDrawing && !(useRoot && node.name == "symbol")) return false
        val eligible = if (node["requiredFonts"] == null) node.passesRenderingConditions(fonts)
            else styles.passesFontConditions(node, ::localFont)
        if (!eligible) return false
        if (!path.add(node)) return true
        try {
            val style = styles.resolve(node, parent, useRoot, template)
            if (style["display"] == "none") return true
            // The element's own opacity animation can make the subtree visible again.
            val transparent = !clipping && svgLength(style["opacity"], 1f, 1f) <= 0f
            summary.include(node, style, opacityOnly = transparent)
            if (summary.done || transparent) return true
            effects(style, clipping)
            when (node.name) {
                "use" -> href(node)?.let { target ->
                    withContext(style) { visit(target, style, useRoot = true, clipping = clipping) }
                }
                "feImage" -> href(node)?.let { visit(it) }
                else -> {
                    if (!clipping && node.name in paintedElements) paint(node, style)
                    children(node, style, clipping = clipping)
                }
            }
        } finally {
            path.remove(node)
        }
        return true
    }

    private fun children(node: SvgNode, style: SvgStyle, template: SvgUseShadow? = null, clipping: Boolean = false) {
        for (child in node.children) {
            if (summary.done) break
            val eligible = visit(child, style, template = template, clipping = clipping)
            if (eligible && node.name == "switch") break
        }
    }

    private fun effects(style: SvgStyle, clipping: Boolean) {
        if (!style.hasEffectsOrClip) return
        reference(style["clip-path"], "clipPath")
        if (clipping) return
        style["mask-image"]?.let { images ->
            for (image in splitTopLevelCommaList(images).orEmpty()) reference(image, "mask")
        }
        style["filter"]?.let { value ->
            for (filter in cssFilters(value, style).orEmpty()) {
                if (filter is CssFilter.Reference) reference(filter.value, "filter")
            }
        }
    }

    private fun paint(node: SvgNode, style: SvgStyle) {
        // Context paint carries the host's paint server, not its separate fill/stroke opacity.
        if (svgLength(style["fill-opacity"], 1f, 1f) > 0f) paintReference(style["fill"])
        val stroke = style["stroke"]
        if (!style.hasMarkers && (stroke == null || stroke == "none")) return
        val viewport = styles.smilViewport ?: SvgViewport(300f, 150f)
        val width = svgLength(style["stroke-width"], viewport.diagonal, 1f, svgLength(style["font-size"], 16f, 16f), viewport)
        if (width > 0f && svgLength(style["stroke-opacity"], 1f, 1f) > 0f) paintReference(stroke)
        if (!style.hasMarkers) return
        // Use the same sampled geometry as drawMarkers, including closed and compound paths.
        val shape = svgShape(node, viewport, includeMarkers = true, value = style::get, smilSample = styles.timingSmilSample) ?: return
        if (shape.markers.isEmpty()) return
        withContext(style) {
            reference(style["marker-start"], "marker", width)
            if (shape.markers.size > 2) reference(style["marker-mid"], "marker", width)
            reference(style["marker-end"], "marker", width)
        }
    }

    // SVG 2 §13.2: resolve each context paint through the corresponding host, not both host paints.
    private fun paintReference(value: String?) {
        var ink = value
        var host = context
        while (host != null) {
            ink = when {
                ink.equals("context-fill", true) -> host.style["fill"]
                ink.equals("context-stroke", true) -> host.style["stroke"]
                else -> break
            }
            host = host.parent
        }
        reference(ink)
    }

    private fun reference(value: String?, expected: String? = null, strokeWidth: Float = 1f) {
        if (summary.done) return
        val url = svgPaintUrl(value) ?: return
        val node = local(url.href) ?: return
        if (node.inTextSubtree && node.name != "filter") return
        if (expected == null) {
            if (node.name !in paintServers) return
        } else if (url.fallback.isNotEmpty() || node.name != expected) return
        if (expected == "marker" && strokeWidth <= 0f && styles.attr(node, "markerUnits") != "userSpaceOnUse") return
        // Markers and masks can resolve to different paints for each host. The path still guards cycles.
        if ((context == null || expected == null) && !definitions.add(node)) return
        charge()
        if (!path.add(node)) return
        try {
            // Definitions inherit through their own ancestors, not the element using the URL.
            val style = styles.resolve(node)
            if (expected == "marker") {
                val viewport = styles.smilViewport ?: SvgViewport(300f, 150f)
                val size = svgLength(style["font-size"], 16f, 16f)
                if (svgGeometrySize(styles.attr(node, "markerWidth"), viewport.width, 3f, size, viewport) <= 0f ||
                    svgGeometrySize(styles.attr(node, "markerHeight"), viewport.height, 3f, size, viewport) <= 0f
                ) return
            }
            summary.include(node, style)
            if (summary.done) return
            when (node.name) {
                "solidColor" -> return // SVG Tiny 1.2 §11.14.2: only the server's own style supplies the paint.
                "pattern" -> withContext(null) { templateContents(node, style) }
                "linearGradient", "radialGradient", "filter" -> templateContents(node, style)
                else -> {
                    val clipping = node.name == "clipPath"
                    effects(style, clipping)
                    children(node, style, clipping = clipping)
                }
            }
        } finally {
            path.remove(node)
        }
    }

    private fun templateContents(node: SvgNode, style: SvgStyle) {
        // SVG 2 §14.1.1: clone only the first template with relevant content, including across gradient kinds.
        val gradient = node.name == "linearGradient" || node.name == "radialGradient"
        val filter = node.name == "filter"
        val visited = HashSet<SvgNode>()
        var source = node
        while (visited.add(source)) {
            charge()
            require(visited.size <= SVG_MAX_REFERENCE_DEPTH) { "SVG template inheritance exceeds limits" }
            val hasContent = if (filter) source.children.any { filterPrimitiveArity(it.name) != null }
                else source.hasPaintTemplateContent()
            if (hasContent) {
                val shadow = if (source === node || filter) null else SvgUseShadow(source, style.language, childrenOnly = true)
                when {
                    gradient -> for (stop in source.children) {
                        charge()
                        if (stop.name == "stop" && !stop.isXhtml) {
                            summary.include(stop, styles.resolve(stop, style, template = shadow))
                            if (summary.done) return
                        }
                    }
                    filter -> for (primitive in source.children) {
                        if (filterPrimitiveArity(primitive.name) != null) visit(primitive)
                        if (summary.done) return
                    }
                    else -> children(source, style, shadow)
                }
                return
            }
            val next = href(source) ?: return
            if (next.name != node.name && !(gradient && (next.name == "linearGradient" || next.name == "radialGradient"))) return
            source = next
        }
    }

    private companion object {
        val paintedElements = setOf(
            "rect", "circle", "ellipse", "line", "polyline", "polygon", "path", "text", "tspan", "textPath", "textArea", "tref", "altGlyph",
        )
    }
}
