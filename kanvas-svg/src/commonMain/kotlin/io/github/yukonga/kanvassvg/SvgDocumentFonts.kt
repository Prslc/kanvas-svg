package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Canvas
import io.github.yukonga.kanvassvg.graphics.Matrix
import io.github.yukonga.kanvassvg.graphics.Paint
import io.github.yukonga.kanvassvg.graphics.Path
import kotlin.math.abs

internal class SvgFontTarget(val node: SvgNode, val styles: SvgStyles)
internal typealias SvgFontTargetLookup = (String, SvgNode, String?) -> SvgFontTarget?

internal fun SvgStyles.passesFontConditions(node: SvgNode, target: SvgFontTargetLookup): Boolean =
    node.passesRenderingConditions(fonts) { documentFonts.supportsFamily(it, target) }

internal interface SvgVariationMap {
    fun supports(base: Int, selector: Int, hasBase: Boolean): Boolean
}

// Families can be inherited by thousands of scopes. Count their text once when
// parsing, and separately bound actual face lookups and candidate/glyph comparisons.
internal class SvgFontWork(private var cmapBytes: Int = SvgParseOptions.DEFAULT_MAX_BYTES) {
    private val variationMaps by lazy { HashMap<Int, SvgVariationMap?>() }
    private var nameUnits = SVG_MAX_WORK * 64
    private var lookups = SVG_MAX_WORK
    private var probes = SVG_MAX_WORK * 32

    fun variationMap(id: Int, read: () -> SvgVariationMap?): SvgVariationMap? {
        if (id !in variationMaps) variationMaps[id] = read()
        return variationMaps[id]
    }

    fun readCmap(bytes: Int) {
        require(bytes in 0..cmapBytes) { "SVG font table work exceeds limits" }
        cmapBytes -= bytes
    }

    fun names(units: Int) {
        require(units <= nameUnits) { "SVG font family work exceeds limits" }
        nameUnits -= units
    }

    fun lookup(name: String? = null) {
        require(lookups > 0) { "SVG font lookup work exceeds limits" }
        lookups--
        if (name != null) names(name.length)
    }

    fun probe(count: Int = 1) {
        require(count <= probes) { "SVG font matching work exceeds limits" }
        probes -= count
    }
}

private data class FontSelectionKey(
    val family: String, val size: Float, val weight: String?, val style: String?, val variant: String?, val stretch: String?,
    val matchWebRanges: Boolean,
)

internal class SvgDocumentFonts(
    private val root: SvgNode,
    cssFaces: List<SvgFontFace>,
    detachedSubtrees: List<DetachedSvgSubtree> = emptyList(),
    val work: SvgFontWork = SvgFontWork(),
) {
    private val fonts = HashMap<SvgNode, SvgDocumentFont>()
    private val glyphs = HashMap<SvgNode, SvgFontGlyph>()
    private val faces = HashMap<String, MutableList<SvgFontFace>>()
    private val sources = HashMap<SvgFontFace, SvgDocumentFont?>()
    private val parsedFamilies = HashMap<String, List<SvgFontFamily>>()
    private val selections = HashMap<FontSelectionKey, SvgFontChoices?>()

    fun families(value: String?): List<SvgFontFamily> {
        if (value == null) return emptyList()
        return parsedFamilies.getOrPut(value) {
            work.names(value.length)
            val parsed = svgFontFamilies(value).orEmpty()
            // Repeating the same face cannot extend its coverage. Keep quoted
            // family names distinct from unquoted generic keywords.
            if (parsed.size < 2) parsed else parsed.distinctBy { it.name.lowercase() to it.quoted }
        }
    }

    init {
        fun register(face: SvgFontFace) {
            for (family in face.families) faces.getOrPut(family.name.lowercase(), ::ArrayList).add(face)
        }
        fun index(node: SvgNode, parent: SvgNode?) {
            if (node.name == "font") {
                val font = SvgDocumentFont(node, work)
                fonts[node] = font
                for (glyph in font.glyphs) glyphs[glyph.node] = glyph
            }
            if (node.name == "font-face") register(SvgFontFace(node.attributes, node, parent?.let(fonts::get)))
            for (child in node.children) index(child, node)
        }
        index(root, null)
        for (detached in detachedSubtrees) index(detached.node, detached.parent)
        for (face in cssFaces) register(face)
    }

    fun choices(style: SvgStyle, target: SvgFontTargetLookup, webRanges: SvgFontResources? = null): SvgFontChoices? {
        if (faces.isEmpty()) return null
        val value = style["font-family"] ?: return null
        val size = svgLength(style["font-size"], 16f, 16f)
        val key = FontSelectionKey(value, size, style["font-weight"], style["font-style"], style["font-variant"], style["font-stretch"], webRanges != null)
        if (key in selections) return selections[key]
        val families = families(value)
        work.probe(families.size)
        val candidates = families.mapIndexed { index, family ->
            work.names(family.name.length)
            val name = family.name.lowercase()
            val matching = if (!family.quoted && name in svgGenericFontFamilies) emptyList() else faces[name].orEmpty()
            work.probe(matching.size)
            val entries = matching.mapNotNull { face ->
                if (!face.supportsSize(size)) return@mapNotNull null
                // An unhinted URL may supply either an SVG font or a native one.
                // Probing its MIME type is itself a load, so defer the SVG probe too.
                if (face.uris.isNotEmpty() && face.webSources.isNotEmpty() && face.coverage.isNotEmpty() &&
                    !work.covers(face.coverage, ' '.code)
                ) {
                    SvgFontCandidate(null, face.coverage, face.score(style)) { source(face, target) }
                } else source(face, target)?.let { SvgFontCandidate(it, face.coverage, face.score(style)) }
            }
            // Backends with their own cluster matcher select these faces there.
            val ranges = if (webRanges != null && matching.any { it.webSources.isNotEmpty() && it.coverage.isNotEmpty() }) {
                work.lookup(family.name)
                webRanges.resolve(family, fontFaceWeight(style), key.style == "italic" || key.style == "oblique")
            } else null
            SvgFontFamilyChoice(family, index, entries.sortedBy { it.score }, ranges)
        }
        val selected = if (candidates.any { it.fonts.isNotEmpty() || it.ranges != null }) SvgFontChoices(candidates, work) else null
        selections[key] = selected
        return selected
    }

    fun alternates(node: SvgNode, style: SvgStyle, target: SvgFontTargetLookup): List<SvgFontReference>? {
        fun glyph(ref: SvgNode, refStyle: SvgStyle, owner: SvgDocumentFonts): SvgFontGlyph? {
            val href = ref["href"]
            if (href != null) {
                val resolved = target(href, ref, null) ?: return null
                return resolved.styles.documentFonts.glyphs[resolved.node]
            }
            if (ref["format"]?.equals("svg", ignoreCase = true) == false) return null
            val name = ref["glyphRef"] ?: return null
            return owner.choices(refStyle, target)?.namedGlyph(name)
        }
        val href = node["href"] ?: return glyph(node, style, this)?.let { listOf(SvgFontReference(it)) }
        val reference = target(href, node, null) ?: return null
        reference.styles.documentFonts.glyphs[reference.node]?.let { return listOf(SvgFontReference(it)) }
        if (reference.node.name != "altGlyphDef") return null
        fun references(container: SvgNode): List<SvgFontReference>? {
            val refs = ArrayList<SvgFontReference>()
            for (child in container.children) {
                if (child.name != "glyphRef") continue
                val refStyle = reference.styles.resolve(child, style)
                val resolved = glyph(child, refStyle, reference.styles.documentFonts) ?: return null
                refs.add(SvgFontReference(resolved, child))
            }
            return refs.takeUnless { it.isEmpty() }
        }
        if (reference.node.children.any { it.name == "glyphRef" }) return references(reference.node)
        return reference.node.children.firstNotNullOfOrNull { item ->
            if (item.name == "altGlyphItem") references(item) else null
        }
    }

    fun webFont(
        family: String, weight: Int, italic: Boolean, load: (SvgFontSource, String?) -> SvgResolvedFont?,
    ): List<SvgFontResource>? {
        val candidates = faces[family.lowercase()] ?: return null
        work.probe(candidates.size)
        val slant = if (italic) "italic" else "normal"
        val ordered = candidates.asReversed().filter { it.webSources.isNotEmpty() }.sortedBy { it.matchScore(weight, slant) }
        fun resource(face: SvgFontFace) = SvgFontResource(face.coverage) {
            face.webSources.firstNotNullOfOrNull {
                work.lookup()
                load(it, face.base)
            }
        }
        // CSS Fonts 4 §4.5.1, §5.2: only ranges of the selected style
        // constitute a composite face, in reverse order of declaration.
        val ranged = ordered.filter { it.coverage.isNotEmpty() }
        for (face in ordered) {
            if (ranged.any { work.probe(); face.sameStyle(it) }) {
                return candidates.asReversed().mapNotNull { part ->
                    if (part.webSources.isNotEmpty() && face.sameStyle(part)) resource(part) else null
                }
            }
            val single = resource(face)
            if (single.face != null) return listOf(single)
        }
        return null
    }

    fun supportsFamily(name: String, target: SvgFontTargetLookup): Boolean =
        faces[name.lowercase()].orEmpty().any { source(it, target) != null }

    private fun source(face: SvgFontFace, target: SvgFontTargetLookup): SvgDocumentFont? {
        face.font?.let { return it }
        if (face in sources) return sources[face]
        val font = face.uris.firstNotNullOfOrNull { source ->
            work.lookup()
            val resolved = target(source.href, source.origin ?: root, face.base) ?: return@firstNotNullOfOrNull null
            resolved.styles.documentFonts.fontAt(resolved.node)
        }
        sources[face] = font
        return font
    }

    private fun fontAt(node: SvgNode): SvgDocumentFont? = when (node.name) {
        "font" -> fonts[node]
        "svg" -> fonts.values.singleOrNull()
        else -> null
    }
}

private fun fontFaceWeight(style: SvgStyle): Int = when (val value = style["font-weight"]) {
    "bold", "bolder" -> 700
    "lighter" -> 300
    else -> value?.toIntOrNull()?.coerceIn(1, 1000) ?: 400
}

private val normalFontStyle = listOf("normal")
private val normalFontWeight = listOf(400..400)

internal class SvgFontFace(
    attributes: Map<String, String>,
    node: SvgNode? = null,
    val font: SvgDocumentFont? = null,
    val base: String? = null,
    cssSvgSources: List<SvgFontSource> = emptyList(),
    val webSources: List<SvgFontSource> = emptyList(),
) {
    val families = attributes["font-family"]?.let(::svgFontFamilies).orEmpty()
    val coverage = attributes["unicode-range"].fontList().mapNotNull(::svgFontUnicodeRange)
    val uris = if (node == null) cssSvgSources else node.children.firstOrNull { it.name == "font-face-src" }
        ?.children.orEmpty().mapNotNull { child ->
            if (child.name != "font-face-uri") return@mapNotNull null
            val formats = child.children.filter { it.name == "font-face-format" }
            if (formats.isNotEmpty() && formats.none { supportsSvgFontFormat(it["string"].orEmpty()) }) return@mapNotNull null
            child["href"]?.let { SvgFontSource(it, child) }
        }
    private val styles = attributes["font-style"].fontList()
    private val weights = attributes["font-weight"].fontList().mapNotNull { value ->
        val parts = value.split(' ', '\t', '\r', '\n', '\u000c').filter(String::isNotEmpty)
        when (parts.size) {
            1 -> parseFontFaceWeight(parts[0])?.let { it..it }
            2 -> {
                val start = parseFontFaceWeight(parts[0])
                val end = parseFontFaceWeight(parts[1])
                if (start != null && end != null && start <= end) start..end else null
            }
            else -> null
        }
    }
    private val variants = attributes["font-variant"].fontList().ifEmpty { listOf("normal") }
    private val stretches = attributes["font-stretch"].fontList().ifEmpty { listOf("normal") }
    private val sizes = attributes["font-size"].fontList().takeUnless { it.isEmpty() || it == listOf("all") }
        ?.map { token ->
            if (svgAbsoluteFontSize.matches(token)) svgLength(token, 0f).takeIf { it > 0f && it.isFinite() } else null
        }?.takeIf { values -> values.all { it != null } }?.filterNotNull()

    fun supportsSize(size: Float): Boolean = sizes?.any { abs(it - size) <= 0.5f } ?: true

    fun sameStyle(other: SvgFontFace): Boolean =
        styles.ifEmpty { normalFontStyle } == other.styles.ifEmpty { normalFontStyle } &&
            weights.ifEmpty { normalFontWeight } == other.weights.ifEmpty { normalFontWeight } &&
            stretches == other.stretches && variants == other.variants

    fun score(style: SvgStyle): Int {
        val slant = style["font-style"]?.substringBefore(' ') ?: "normal"
        val weight = fontFaceWeight(style)
        val stretch = style["font-stretch"] ?: "normal"
        val stretchScore = if (stretch in stretches || "all" in stretches) 0 else 1
        val variantScore = if ((style["font-variant"] ?: "normal") in variants) 0 else 1
        return stretchScore * 40_000 + matchScore(weight, slant) * 2 + variantScore
    }

    fun matchScore(weight: Int, slant: String): Int {
        val slantScore = when {
            slant in styles -> 0
            styles.isEmpty() || "all" in styles -> 1
            slant != "normal" && ("italic" in styles || "oblique" in styles) -> 2
            else -> 3
        }
        val weightScore = if (weights.isEmpty()) 1 else weights.minOf { range ->
            val candidate = weight.coerceIn(range.first, range.last)
            val distance = abs(candidate - weight)
            when {
                distance == 0 -> 0
                weight in 400..500 && candidate in weight..500 -> 2 + distance
                weight < 400 && candidate < weight || weight in 400..500 && candidate < weight || weight > 500 && candidate > weight -> 103 + distance
                else -> 1104 + distance
            }
        }
        return slantScore * 5_000 + weightScore
    }
}

internal class SvgFontSource(val href: String, val origin: SvgNode?)

internal class SvgFontCandidate(
    val font: SvgDocumentFont?, val coverage: List<IntRange>, val score: Int, private val deferred: (() -> SvgDocumentFont?)? = null,
) {
    fun resolve(): SvgDocumentFont? = font ?: deferred?.invoke()
}

internal class SvgFontFamilyChoice(family: SvgFontFamily, index: Int, val fonts: List<SvgFontCandidate>, resources: List<SvgFontResource>?) {
    val native = SvgFontMatch.Native(family, index)
    val ranges = resources?.map { SvgFontMatch.Native(family, index, it) }
    val hasDocumentFont = fonts.any { it.font != null }
}

internal class SvgFontChoices(private val families: List<SvgFontFamilyChoice>, private val work: SvgFontWork) {
    val hasWebRanges = families.any { it.ranges != null }
    private val deferred = if (hasWebRanges || families.any { it.hasDocumentFont }) null else families.flatMap { it.fonts }
    val primary = families.firstOrNull()?.fonts?.firstNotNullOfOrNull { it.font }

    fun namedGlyph(name: String): SvgFontGlyph? = families.firstNotNullOfOrNull { family ->
        work.probe()
        family.fonts.firstNotNullOfOrNull { candidate ->
            work.probe()
            candidate.resolve()?.glyphs?.firstOrNull {
                work.probe(1 + it.names.size)
                name in it.names || name == (it.node["id"] ?: it.node["xml:id"])
            }
        }
    }

    fun match(
        text: CharSequence,
        offset: Int,
        limit: Int,
        vertical: Boolean,
        language: String?,
        nativeHasGlyph: (SvgFontMatch.Native, Int) -> Boolean,
    ): SvgFontMatch? {
        val codePoint = svgFontCodePointAt(text, offset)
        val next = offset + if (codePoint > 0xffff) 2 else 1
        // Leave native-only spans intact for the platform's cluster matcher.
        if (deferred != null && deferred.none { work.covers(it.coverage, codePoint) && it.resolve() != null }) return null
        var missing: SvgFontGlyph? = null
        for (family in families) {
            work.probe()
            var documentFace = family.hasDocumentFont
            for (candidate in family.fonts) {
                work.probe()
                if (candidate.coverage.isNotEmpty() && !work.covers(candidate.coverage, codePoint)) continue
                val font = candidate.resolve() ?: continue
                documentFace = true
                font.match(text, offset, limit, vertical, language, candidate.coverage)?.let {
                    return SvgFontMatch.Document(it, offset + it.unicode.length)
                }
                if (missing == null) missing = font.missing
            }
            if (documentFace) continue
            val ranges = family.ranges
            if (ranges == null) {
                if (nativeHasGlyph(family.native, codePoint)) return family.native
            } else for (part in ranges) {
                work.probe()
                if (checkNotNull(part.resource).covers(codePoint, work) && nativeHasGlyph(part, codePoint)) return part
            }
        }
        return missing?.takeUnless { text[offset].category == CharCategory.FORMAT }?.let { SvgFontMatch.Document(it, next) }
    }
}

internal sealed interface SvgFontMatch {
    class Document(val glyph: SvgFontGlyph, val end: Int) : SvgFontMatch
    class Native(val family: SvgFontFamily, val index: Int, val resource: SvgFontResource? = null) : SvgFontMatch
}

internal fun SvgFontWork.covers(coverage: List<IntRange>, point: Int): Boolean = coverage.any {
    probe()
    point in it
}

internal class SvgDocumentFont(val node: SvgNode, private val work: SvgFontWork) {
    private val face = node.children.firstOrNull { it.name == "font-face" }
    val units = face?.get("units-per-em").fontNumber()?.takeIf { it >= 1f } ?: 1000f
    val horizontalX = node["horiz-origin-x"].fontNumber() ?: 0f
    val horizontalY = node["horiz-origin-y"].fontNumber() ?: 0f
    val horizontalAdvance = node["horiz-adv-x"].fontNumber()?.coerceAtLeast(0f) ?: 0f
    val ascent = face?.get("ascent").fontNumber() ?: (units - (node["vert-origin-y"].fontNumber() ?: 0f))
    val descent = abs(face?.get("descent").fontNumber() ?: node["vert-origin-y"].fontNumber() ?: 0f)
    val verticalX = node["vert-origin-x"].fontNumber() ?: horizontalAdvance * 0.5f
    val verticalY = node["vert-origin-y"].fontNumber() ?: ascent
    val verticalAdvance = node["vert-adv-y"].fontNumber()?.coerceAtLeast(0f) ?: units
    val glyphs = node.children.mapNotNull { if (it.name == "glyph") SvgFontGlyph(this, it) else null }
    val missing = node.children.firstOrNull { it.name == "missing-glyph" }?.let { SvgFontGlyph(this, it) }
    private val byInitial = glyphs.filter { it.unicode.isNotEmpty() }.groupBy { it.unicode[0] }
    private val horizontalKerning = node.children.filter { it.name == "hkern" }.mapNotNull(::svgFontKern)
    private val verticalKerning = node.children.filter { it.name == "vkern" }.mapNotNull(::svgFontKern)

    fun match(
        text: CharSequence, offset: Int, limit: Int, vertical: Boolean, language: String?,
        coverage: List<IntRange> = emptyList(),
    ): SvgFontGlyph? {
        val possible = byInitial[text[offset]] ?: return null
        var coveredUntil = offset
        candidates@ for (glyph in possible) {
            work.probe()
            val after = offset + glyph.unicode.length
            if (after > limit) continue
            // byInitial matched the first unit. Charge only the remaining prefix
            // actually examined; a long ligature can fail on the next character.
            for (index in 1 until glyph.unicode.length) {
                work.probe()
                if (text[offset + index] != glyph.unicode[index]) continue@candidates
            }
            if (glyph.orientation == if (vertical) "h" else "v") continue
            if (coverage.isNotEmpty()) {
                while (coveredUntil < after) {
                    val codePoint = svgFontCodePointAt(text, coveredUntil)
                    if (!work.covers(coverage, codePoint)) break
                    coveredUntil += if (codePoint > 0xffff) 2 else 1
                }
                if (coveredUntil < after) continue
            }
            if (glyph.languages.isNotEmpty() && (language == null || glyph.languages.none { preferred ->
                work.probe()
                language.equals(preferred, ignoreCase = true) || language.length > preferred.length &&
                    language[preferred.length] == '-' && language.startsWith(preferred, ignoreCase = true)
            })) continue
            if (glyph.arabicForm != null || glyph.unicode[0] in '\u0600'..'\u08ff' || glyph.unicode[0] == '\ud803') {
                if ((glyph.arabicForm ?: "isolated") != svgArabicForm(text, offset, after)) continue
            }
            return glyph
        }
        return null
    }

    fun kerning(first: SvgFontGlyph, second: SvgFontGlyph, vertical: Boolean): Float {
        if (second.font !== this) return 0f
        val pairs = if (vertical) verticalKerning else horizontalKerning
        return pairs.firstOrNull { it.first.matches(first) && it.second.matches(second) }?.amount ?: 0f
    }

    fun adjustedSize(size: Float, adjustment: SvgFontSizeAdjust?): Float {
        if (adjustment == null) return size
        val metric = when (adjustment.metric) {
            SvgFontMetric.ExHeight -> face?.get("x-height").fontNumber()
            SvgFontMetric.CapHeight -> face?.get("cap-height").fontNumber()
            SvgFontMetric.ChWidth -> match("0", 0, 1, false, null)?.horizontalAdvance
            SvgFontMetric.IcWidth -> match("水", 0, 1, false, null)?.horizontalAdvance ?: units
            SvgFontMetric.IcHeight -> match("水", 0, 1, true, null)?.verticalAdvance ?: units
        }
        return adjustment.usedSize(size, (metric ?: 0f) / units, 16_384f)
    }

    fun baseline(name: String, size: Float): Float {
        val alphabetic = face?.get("alphabetic").fontNumber() ?: 0f
        val position = when (name) {
            "central" -> (ascent - descent) * 0.5f
            "middle" -> (face?.get("x-height").fontNumber() ?: units * 0.5f) * 0.5f
            "text-top", "text-before-edge", "before-edge" -> ascent
            "text-bottom", "text-after-edge", "after-edge" -> -descent
            "hanging" -> face?.get("hanging").fontNumber() ?: ascent * 0.8f
            "mathematical" -> face?.get("mathematical").fontNumber() ?: ascent * 0.5f
            "ideographic" -> face?.get("ideographic").fontNumber() ?: -descent
            else -> alphabetic
        }
        return (position - alphabetic) * size / units
    }
}

internal class SvgFontGlyph(val font: SvgDocumentFont, val node: SvgNode) {
    val unicode = node["unicode"].orEmpty()
    val names = node["glyph-name"].fontList()
    val languages = node["lang"].fontList()
    val orientation = node["orientation"]
    val arabicForm = node["arabic-form"]
    val horizontalAdvance = node["horiz-adv-x"].fontNumber()?.coerceAtLeast(0f) ?: font.horizontalAdvance
    val verticalAdvance = node["vert-adv-y"].fontNumber()?.coerceAtLeast(0f) ?: font.verticalAdvance
    val verticalX = node["vert-origin-x"].fontNumber() ?: font.verticalX
    val verticalY = node["vert-origin-y"].fontNumber() ?: font.verticalY
    val outline by lazy { node["d"]?.let(::svgInlineTextPath)?.path }
    val hasChildren = node.children.any { it.name !in svgFontDefinitionElements && it.name !in svgFontDescriptiveElements }
}

internal class SvgFontReference(val glyph: SvgFontGlyph, private val node: SvgNode? = null) {
    val x = node?.get("x").fontNumber()
    val y = node?.get("y").fontNumber()
    val dx = node?.get("dx").fontNumber() ?: 0f
    val dy = node?.get("dy").fontNumber() ?: 0f
}

internal class SvgFontPlacement(val glyph: SvgFontGlyph, val scale: Float, val x: Float, val y: Float)

internal class SvgFontRun private constructor(
    val placements: List<SvgFontPlacement>, val advance: Float, val upright: Boolean, val size: Float,
) {
    fun kerning(next: SvgFontRun, rtl: Boolean): Float {
        if (upright != next.upright || size != next.size) return 0f
        val left = (if (rtl) next else this).placements.last().glyph
        val right = (if (rtl) this else next).placements.first().glyph
        val scale = (if (rtl) next else this).placements.last().scale
        return -left.font.kerning(left, right, upright) * scale
    }

    companion object {
        fun place(glyph: SvgFontGlyph, size: Float, upright: Boolean, adjustment: SvgFontSizeAdjust?): SvgFontRun {
            val scale = glyph.font.adjustedSize(size, adjustment) / glyph.font.units
            val x = if (upright) -glyph.verticalX else -glyph.font.horizontalX
            val y = if (upright) glyph.verticalY else glyph.font.horizontalY
            val advance = if (upright) glyph.verticalAdvance else glyph.horizontalAdvance
            return SvgFontRun(listOf(SvgFontPlacement(glyph, scale, x * scale, y * scale)), advance * scale, upright, size)
        }

        fun place(refs: List<SvgFontReference>, size: Float, upright: Boolean, kern: Boolean, adjustment: SvgFontSizeAdjust?): SvgFontRun {
            var inline = 0f
            var block = 0f
            var previous: SvgFontGlyph? = null
            val placements = refs.map { ref ->
                val glyph = ref.glyph
                val font = glyph.font
                val scale = font.adjustedSize(size, adjustment) / font.units
                val kerning = if (kern && previous?.font === font) font.kerning(checkNotNull(previous), glyph, upright) * scale else 0f
                val x: Float
                val y: Float
                if (upright) {
                    inline = (ref.y?.times(-scale) ?: (inline - kerning)) - ref.dy * scale
                    block = (ref.x?.times(scale) ?: block) + ref.dx * scale
                    x = block - glyph.verticalX * scale
                    y = inline + glyph.verticalY * scale
                    inline += glyph.verticalAdvance * scale
                } else {
                    inline = (ref.x?.times(scale) ?: (inline - kerning)) + ref.dx * scale
                    block = (ref.y?.times(-scale) ?: block) - ref.dy * scale
                    x = inline - font.horizontalX * scale
                    y = block + font.horizontalY * scale
                    inline += glyph.horizontalAdvance * scale
                }
                previous = glyph
                SvgFontPlacement(glyph, scale, x, y)
            }
            return SvgFontRun(placements, inline, upright, size)
        }
    }
}

internal val svgFontDefinitionElements = setOf(
    "font", "font-face", "font-face-src", "font-face-uri", "font-face-format", "font-face-name",
    "glyph", "missing-glyph", "hkern", "vkern", "altGlyphDef", "altGlyphItem", "glyphRef",
)
private val svgFontDescriptiveElements = setOf("title", "desc", "metadata", "defs", "style")

internal fun svgFontKerningEnabled(style: SvgStyle): Boolean =
    style["font-kerning"] != "none" && when (style["kerning"]) {
        null, "auto", "normal" -> true
        else -> false
    }

private val svgFontKerningProperties = arrayOf("font-family", "font-size", "font-style", "font-weight", "font-variant", "font-stretch", "font-size-adjust")

internal fun svgFontKernStylesMatch(first: SvgStyle, second: SvgStyle): Boolean =
    svgFontKerningEnabled(first) && svgFontKerningEnabled(second) &&
        (first === second || svgFontKerningProperties.all { first[it] == second[it] })

internal inline fun svgFontLigatureBoundaries(count: Int, positioned: (Int) -> Boolean): IntArray {
    val boundaries = IntArray(count)
    var boundary = count
    for (index in count - 1 downTo 0) {
        boundaries[index] = boundary
        if (index != 0 && positioned(index)) boundary = index
    }
    return boundaries
}

internal fun svgFontCodePointAt(text: CharSequence, offset: Int): Int {
    val first = text[offset]
    val second = if (first.isHighSurrogate()) text.getOrNull(offset + 1) else null
    return if (second != null && second.isLowSurrogate()) 0x10000 + ((first.code - 0xd800) shl 10) + second.code - 0xdc00 else first.code
}

private class SvgFontKern(val first: SvgKernSelector, val second: SvgKernSelector, val amount: Float)

private class SvgKernSelector(val names: List<String>, val unicode: List<String>, val ranges: List<IntRange>) {
    fun matches(glyph: SvgFontGlyph): Boolean = glyph.names.any { it in names } || glyph.unicode in unicode ||
        glyph.unicode.isNotEmpty() && ranges.isNotEmpty() && run {
            val code = svgFontCodePointAt(glyph.unicode, 0)
            glyph.unicode.length == (if (code > 0xffff) 2 else 1) && ranges.any { code in it }
        }
}

private fun svgFontKern(node: SvgNode): SvgFontKern? {
    fun selector(index: Int): SvgKernSelector? {
        val names = node["g$index"].fontList()
        val raw = node["u$index"]
        val unicode = if (raw == " ") listOf(raw) else raw.fontList()
        if (names.isEmpty() && unicode.isEmpty()) return null
        return SvgKernSelector(names, unicode.filterNot { it.startsWith("U+", ignoreCase = true) }, unicode.mapNotNull(::svgFontUnicodeRange))
    }
    return SvgFontKern(selector(1) ?: return null, selector(2) ?: return null, node["k"].fontNumber() ?: 0f)
}

// Anchor both alternatives together: a wildcard range must not match a shorter hex prefix.
private val unicodeRange = Regex("[uU]\\+(?:([a-fA-F0-9]{1,6})(?:-([a-fA-F0-9]{1,6}))?|([a-fA-F0-9]{0,5})(\\?{1,6}))")

private fun svgFontUnicodeRange(value: String): IntRange? {
    val match = unicodeRange.matchEntire(value) ?: return null
    val (start, end, prefix, wildcards) = match.destructured
    if (wildcards.isNotEmpty()) {
        if (prefix.length + wildcards.length > 6) return null
        return (prefix + "0".repeat(wildcards.length)).toInt(16)..(prefix + "F".repeat(wildcards.length)).toInt(16)
    }
    val first = start.toInt(16)
    return first..(end.toIntOrNull(16) ?: first)
}

private fun String?.fontNumber(): Float? = this?.toFloatOrNull()?.takeIf { it.isFinite() && abs(it) <= 1e9f }
private val svgAbsoluteFontSize = Regex("[+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?(?:px|in|cm|mm|q|pt|pc)?", RegexOption.IGNORE_CASE)

private fun String?.fontList(): List<String> = this?.split(',')?.mapNotNull { it.trim().ifEmpty { null } }.orEmpty()

internal class SvgFontGraphics(val glyph: SvgFontGlyph, val transform: Matrix)

internal class SvgFontGraphicsRun(
    override val fontGraphics: SvgFontGraphics,
    override val owner: SvgNode,
    override val style: SvgStyle,
    override val opacityGroups: List<SvgTextOpacityGroup>,
) : SvgTextRun {
    override val path = Path()
    override val colorGlyphBounds = null
    override val positionedGlyphBounds = null
    override fun drawPositionedGlyphs(canvas: Canvas, paint: Paint) = Unit
    override fun drawColorGlyphs(canvas: Canvas, alpha: Int) = Unit
}

private val webFontFormats = setOf("woff", "woff2", "truetype", "opentype", "collection")
private val supportedFontTechs = setOf(
    "variations", "features-opentype", "color-colrv0", "color-colrv1", "color-svg", "color-sbix", "color-cbdt", "palettes",
)

private fun parseFontFaceWeight(value: String): Int? = when (value) {
    "bold" -> 700
    "normal" -> 400
    else -> value.toIntOrNull()?.takeIf { it in 1..1000 }
}

private fun supportsSvgFontFormat(value: String): Boolean = maskList(value)?.any {
    it.trim().trim('"', '\'').equals("svg", ignoreCase = true)
} == true

internal fun parseSvgCssFontFace(body: String, href: String?, origin: SvgNode): SvgFontFace? {
    val declarations = CssCursor(body)
    val descriptors = HashMap<String, String>()
    while (!declarations.ended) {
        val rawProperty = declarations.until(":;").trim().lowercase()
        if (declarations.take() != ':') continue
        val property = if (rawProperty == "font-width") "font-stretch" else rawProperty
        val value = declarations.until(";").trim()
        declarations.take()
        if (property == "unicode-range" && value.split(',').any { item ->
                val range = svgFontUnicodeRange(item.trim())
                range == null || range.isEmpty() || range.last > 0x10ffff
            }) continue
        descriptors[property] = value
    }
    if (descriptors["font-family"].isNullOrBlank()) return null
    val sources = CssCursor(descriptors["src"] ?: return null)
    val svgSources = ArrayList<SvgFontSource>()
    val webSources = ArrayList<SvgFontSource>()
    while (!sources.ended) {
        val source = CssCursor(sources.until(",").trim())
        sources.take()
        if (!source.name().equals("url", ignoreCase = true) || source.take() != '(') continue
        val url = source.url() ?: continue
        source.skipSpace()
        var formats: List<String> = emptyList()
        var validSource = true
        while (!source.ended && validSource) {
            val clause = source.name()?.lowercase()
            if (source.take() != '(') {
                validSource = false
                break
            }
            val arguments = source.until(")")
            if (source.take() != ')') {
                validSource = false
                break
            }
            source.skipSpace()
            when (clause) {
                "format" -> {
                    val parsed = maskList(arguments)?.map { it.trim().trim('"', '\'').lowercase() }
                    if (parsed == null) validSource = false else formats = parsed
                }
                "tech" -> {
                    val techs = maskList(arguments)?.map { it.trim().trim('"', '\'').lowercase() }
                    if (techs == null || !techs.all { it in supportedFontTechs }) validSource = false
                }
                else -> validSource = false
            }
        }
        if (!validSource) continue
        if (formats.isEmpty() || "svg" in formats) svgSources.add(SvgFontSource(url, origin))
        if ('#' !in url && (formats.isEmpty() || formats.any { it in webFontFormats })) webSources.add(SvgFontSource(url, origin))
    }
    return if (svgSources.isEmpty() && webSources.isEmpty()) null
    else SvgFontFace(descriptors, base = href, cssSvgSources = svgSources, webSources = webSources)
}

private fun svgArabicForm(text: CharSequence, offset: Int, end: Int): String {
    fun previous(index: Int): Int = if (index >= 2 && text[index - 1].isLowSurrogate() && text[index - 2].isHighSurrogate()) {
        index - 2
    } else index - 1
    var last = previous(end)
    while (last > offset && svgArabicTransparent(text[last])) last = previous(last)
    val firstJoining = svgArabicJoining(svgFontCodePointAt(text, offset))
    val lastJoining = svgArabicJoining(svgFontCodePointAt(text, last))
    if (firstJoining == 0 && lastJoining == 0) return "isolated"
    var before = previous(offset)
    var after = end
    while (before >= 0 && svgArabicTransparent(text[before])) before = previous(before)
    while (after < text.length && svgArabicTransparent(text[after])) after++
    val joinsBefore = firstJoining and 1 != 0 && before >= 0 && svgArabicJoining(svgFontCodePointAt(text, before)) and 2 != 0
    val joinsAfter = lastJoining and 2 != 0 && after < text.length && svgArabicJoining(svgFontCodePointAt(text, after)) and 1 != 0
    return when {
        joinsBefore && joinsAfter -> "medial"
        joinsBefore -> "terminal"
        joinsAfter -> "initial"
        else -> "isolated"
    }
}

private fun svgArabicTransparent(char: Char): Boolean = when (char.category) {
    CharCategory.NON_SPACING_MARK, CharCategory.ENCLOSING_MARK -> true
    CharCategory.FORMAT -> char != '\u200c' && char != '\u200d'
    else -> false
}

// Right- and dual-joining characters in the Arabic and Syriac blocks, from Unicode DerivedJoiningType.
private fun svgArabicJoining(codePoint: Int): Int = when (codePoint) {
    in 0x622..0x625, 0x627, 0x629, in 0x62f..0x632, 0x648, in 0x671..0x673, in 0x675..0x677,
    in 0x688..0x699, 0x6c0, in 0x6c3..0x6cb, 0x6cd, 0x6cf, in 0x6d2..0x6d3, 0x6d5, in 0x6ee..0x6ef,
    0x710, in 0x715..0x719, 0x71e, 0x728, 0x72a, 0x72c, 0x72f, 0x74d, in 0x759..0x75b, in 0x76b..0x76c,
    0x771, in 0x773..0x774, in 0x778..0x779, 0x867, in 0x869..0x86a, in 0x870..0x882, 0x88e,
    in 0x8aa..0x8ac, 0x8ae, in 0x8b1..0x8b2, 0x8b9, 0x10ec2 -> 1
    0x620, 0x626, 0x628, in 0x62a..0x62e, in 0x633..0x63f, in 0x640..0x647, in 0x649..0x64a,
    in 0x66e..0x66f, in 0x678..0x687, in 0x69a..0x6bf, in 0x6c1..0x6c2, 0x6cc, 0x6ce, in 0x6d0..0x6d1,
    in 0x6fa..0x6fc, 0x6ff, in 0x712..0x714, in 0x71a..0x71d, in 0x71f..0x727, 0x729, 0x72b, in 0x72d..0x72e,
    in 0x74e..0x758, in 0x75c..0x76a, in 0x76d..0x770, 0x772, in 0x775..0x777, in 0x77a..0x77f,
    0x860, in 0x862..0x865, 0x868, in 0x883..0x886, in 0x889..0x88d, 0x88f, in 0x8a0..0x8a9,
    in 0x8af..0x8b0, in 0x8b3..0x8b8, in 0x8ba..0x8c8, 0x200d, in 0x10ec3..0x10ec4, in 0x10ec6..0x10ec7 -> 3
    else -> 0
}
