@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.yukonga.kanvassvg

import org.jetbrains.skia.BreakIterator
import org.jetbrains.skia.Data
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontEdging
import org.jetbrains.skia.FontFeature
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontSlant
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.FontVariation
import org.jetbrains.skia.FontWidth
import org.jetbrains.skia.ManagedString
import org.jetbrains.skia.Path as SkPath
import org.jetbrains.skia.Point
import org.jetbrains.skia.Typeface
import org.jetbrains.skia.icu.CharProperties
import org.jetbrains.skia.impl.use
import org.jetbrains.skia.shaper.FontRun
import org.jetbrains.skia.shaper.HbIcuScriptRunIterator
import org.jetbrains.skia.shaper.RunHandler
import org.jetbrains.skia.shaper.RunInfo
import org.jetbrains.skia.shaper.Shaper
import org.jetbrains.skia.shaper.ShapingOptions
import org.jetbrains.skia.shaper.TrivialBidiRunIterator
import org.jetbrains.skia.shaper.TrivialFontRunIterator
import org.jetbrains.skia.shaper.TrivialLanguageRunIterator
import org.jetbrains.skia.shaper.TrivialScriptRunIterator
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

private const val MAX_TEXT_FONT_SIZE = 16_384f
private const val MAX_CACHED_SYSTEM_TYPEFACES = 64
private const val MAX_CACHED_FONT_FAMILIES = 128
private const val MAX_CACHED_VARIATION_AXES = 64
private const val MAX_CACHED_VARIATION_TYPEFACES = 64

private val sansFamilies = arrayOf<String?>("sans-serif", "Arial", "Helvetica", "Roboto")
private val serifFamilies = arrayOf<String?>("serif", "Times New Roman", "Times")
private val monospaceFamilies = arrayOf<String?>("monospace", "Consolas", "Menlo", "Courier New")

private data class SystemTypefaceKey(
    val family: String?,
    val quoted: Boolean,
    val weight: Int,
    val width: Int,
    val slant: FontSlant,
)

private class CachedTypefaceEntry(val typeface: Typeface?)

private class CachedVariationAxis(
    val tag: String,
    val rawTag: Int,
    val minValue: Float,
    val maxValue: Float,
)

@OptIn(ExperimentalAtomicApi::class)
private val systemTypefaceCache = AtomicReference<Map<SystemTypefaceKey, CachedTypefaceEntry>>(emptyMap())

@OptIn(ExperimentalAtomicApi::class)
private val fontFamilyExistsCache = AtomicReference<Map<String, Boolean>>(emptyMap())

@OptIn(ExperimentalAtomicApi::class)
private val typefaceVariationAxesCache = AtomicReference<Map<Int, List<CachedVariationAxis>>>(emptyMap())

private data class VariedTypefaceKey(
    val baseUniqueId: Int,
    val coordinates: List<Long>,
)

@OptIn(ExperimentalAtomicApi::class)
private val variedTypefaceCache = AtomicReference<Map<VariedTypefaceKey, CachedTypefaceEntry>>(emptyMap())

@OptIn(ExperimentalAtomicApi::class)
private inline fun <K, V> AtomicReference<Map<K, V>>.getOrPutBounded(
    key: K,
    maxEntries: Int,
    resetWhenFull: Boolean = false,
    onDiscard: (V) -> Unit = {},
    create: () -> V,
): Pair<V, Boolean> {
    load()[key]?.let { return it to true }
    val created = create()
    while (true) {
        val current = load()
        current[key]?.let { existing ->
            onDiscard(created)
            return existing to true
        }
        val next = if (current.size >= maxEntries) {
            if (!resetWhenFull) return created to false
            HashMap<K, V>(1).apply { put(key, created) }
        } else {
            HashMap<K, V>(current.size + 1).apply {
                putAll(current)
                put(key, created)
            }
        }
        if (compareAndSet(current, next)) return created to true
    }
}

private fun variationAxesOf(face: Typeface, cacheable: Boolean): List<CachedVariationAxis> {
    if (!cacheable) {
        return face.variationAxes?.map { axis ->
            CachedVariationAxis(axis.tag, axis._tag, axis.minValue, axis.maxValue)
        }.orEmpty()
    }
    val id = face.uniqueId
    val (axes, _) = typefaceVariationAxesCache.getOrPutBounded(id, MAX_CACHED_VARIATION_AXES, resetWhenFull = true) {
        face.variationAxes?.map { axis ->
            CachedVariationAxis(axis.tag, axis._tag, axis.minValue, axis.maxValue)
        }.orEmpty()
    }
    return axes
}

private fun matchSystemTypeface(key: SystemTypefaceKey): Pair<Typeface?, Boolean> {
    val (entry, cached) = systemTypefaceCache.getOrPutBounded(
        key,
        MAX_CACHED_SYSTEM_TYPEFACES,
        onDiscard = { discarded -> discarded.typeface?.takeUnless { it.isClosed }?.close() },
    ) {
        val manager = FontMgr.default
        val requested = FontStyle.NORMAL.withWeight(key.weight).withWidth(key.width).withSlant(key.slant)
        val matched = if (key.family == null) {
            manager.matchFamiliesStyle(sansFamilies, requested)
                ?: manager.legacyMakeTypeface("", requested)
                ?: manager.takeIf { it.familiesCount > 0 }?.makeStyleSet(0)?.use { it.matchStyle(requested) }
        } else if (key.quoted) {
            manager.matchFamilyStyle(key.family, requested)
        } else {
            when (key.family) {
                "sans-serif", "system-ui" -> manager.matchFamiliesStyle(sansFamilies, requested)
                "serif" -> manager.matchFamiliesStyle(serifFamilies, requested)
                "monospace" -> manager.matchFamiliesStyle(monospaceFamilies, requested)
                else -> manager.matchFamilyStyle(key.family, requested)
            }
        }
        CachedTypefaceEntry(matched)
    }
    val face = entry.typeface
    if (face != null && face.isClosed) return null to false
    return face to cached
}

internal actual fun svgHasFontFamily(family: String): Boolean {
    val key = family.lowercase()
    val (exists, _) = fontFamilyExistsCache.getOrPutBounded(key, MAX_CACHED_FONT_FAMILIES, resetWhenFull = true) {
        FontMgr.default.matchFamilyStyle(family, FontStyle.NORMAL)?.use {
            it.familyName.equals(family, ignoreCase = true)
        } == true
    }
    return exists
}

internal actual typealias SvgResolvedFont = Typeface

internal actual fun svgLoadFont(bytes: ByteArray, weight: Int, italic: Boolean): SvgResolvedFont? =
    Data.makeFromBytes(bytes).use { FontMgr.default.makeFromData(it) }

internal actual fun SvgResolvedFont.releaseSvgFont() = close()

internal data class SkikoTextFont(
    private val family: String?,
    val size: Float,
    private val weight: Int,
    private val width: Int,
    private val stretchPercent: Float,
    private val slant: FontSlant,
    private val obliqueSkew: Float?,
    private val geometricPrecision: Boolean,
    private val optimizeSpeed: Boolean,
    private val opticalSizing: Boolean,
    private val synthesizeWeight: Boolean,
    private val synthesizeStyle: Boolean,
    val sizeAdjust: SvgFontSizeAdjust?,
    val letterSpacing: Float,
    val wordSpacing: Float,
    val kerning: Float?,
    val features: SvgFontFeatures,
    private val variations: Map<String, Float>,
) {
    constructor(
        style: SvgStyle, size: Float = svgLength(style["font-size"], 16f, 16f),
        kerning: Float? = if (style["font-kerning"] == "none") 0f else {
            svgLength(style["kerning"], size, Float.NaN, size).takeUnless(Float::isNaN)
        },
    ) : this(
        family = style["font-family"],
        size = size,
        weight = when (val value = style["font-weight"]) {
            "bold", "bolder" -> 700
            "lighter" -> 300
            else -> value?.toIntOrNull()?.coerceIn(1, 1000) ?: 400
        },
        width = skikoFontWidth(style["font-stretch"]),
        stretchPercent = svgFontStretchPercent(style["font-stretch"]),
        slant = when (style["font-style"]) {
            "italic" -> FontSlant.ITALIC
            "oblique" -> FontSlant.OBLIQUE
            else -> FontSlant.UPRIGHT
        },
        obliqueSkew = style.explicitObliqueSkew(),
        geometricPrecision = style["text-rendering"].equals("geometricPrecision", ignoreCase = true),
        optimizeSpeed = style["text-rendering"].equals("optimizeSpeed", ignoreCase = true),
        opticalSizing = !style["font-optical-sizing"].equals("none", ignoreCase = true),
        synthesizeWeight = !style["font-synthesis-weight"].equals("none", ignoreCase = true),
        synthesizeStyle = !style["font-synthesis-style"].equals("none", ignoreCase = true),
        sizeAdjust = svgFontSizeAdjust(style["font-size-adjust"]),
        letterSpacing = svgLength(style["letter-spacing"], size, fontSize = size),
        wordSpacing = svgLength(style["word-spacing"], size, fontSize = size),
        kerning = kerning,
        features = SvgFontFeatures(style, explicitKerning = kerning != null),
        variations = style["font-variation-settings"]?.let(::svgFontVariations).orEmpty(),
    )

    val cacheableFamily: Boolean get() = (family?.length ?: 0) <= MAX_CACHED_TEXT_UNITS && variations.isEmpty()

    inner class Face(private val resource: SvgFontResource?, initial: Font? = null) {
        var font: Font? = initial
            private set
        val restricted: Boolean get() = !resource?.coverage.isNullOrEmpty()

        fun covers(point: Int, work: SvgFontWork): Boolean = resource?.covers(point, work) != false

        fun resolve(point: Int, work: SvgFontWork): Font? {
            if (!covers(point, work)) return null
            font?.let { return it }
            val typeface = resource?.face ?: return null
            // Web fonts supply design metrics; rounding each advance before layout changes anchors and wraps.
            return makeFont(typeface, cacheVariations = false).also {
                it.isLinearMetrics = !optimizeSpeed
                font = it
            }
        }
    }

    // Keep the resolved prefix (including deferred unicode ranges) for the layout.
    // Each span owns only the additional fonts it actually searches after that prefix.
    inner class FontList(
        private val resources: SvgFontResources?, private val matching: SvgDocumentFonts, private val prefix: FontList? = null,
    ) {
        val families = matching.families(family)
        private val faces = ArrayList<Face>()
        private var nextFamily: Int = prefix?.nextFamily ?: 0
        private var selected: Font? = null
        val font: Font get() = checkNotNull(selected)
        val unrestricted: Boolean get() = faces.size == 1 && !faces[0].restricted

        fun selectPrimary() {
            require(size in 0f..MAX_TEXT_FONT_SIZE) { "SVG text font size exceeds its limit" }
            // CSS Fonts §5.2: the first available font for metrics must not exclude space.
            var index = 0
            while (true) {
                val face = faceAt(index++) ?: break
                selected = face.resolve(' '.code, matching.work) ?: continue
                return
            }
            val default = defaultFont(matching.work) ?: if (faces.isNotEmpty()) Font(null, size)
                else throw IllegalArgumentException("No usable font is available for SVG text")
            faces.add(Face(null, default))
            selected = default
        }

        fun selectFamily(match: SvgFontMatch.Native) {
            nextFamily = match.index + 1
            append(match.family)
        }

        fun hasGlyph(point: Int): Boolean {
            for (face in faces) {
                matching.work.probe()
                val candidate = face.resolve(point, matching.work) ?: continue
                if (candidate.getUTF32Glyph(point) == 0.toShort()) continue
                if (selected == null) selected = candidate
                return true
            }
            return false
        }

        fun faceAt(index: Int): Face? {
            val first = prefix?.faces
            if (first != null && index < first.size) return first[index]
            val local = index - (first?.size ?: 0)
            while (local >= faces.size && nextFamily < families.size) append(families[nextFamily++])
            return faces.getOrNull(local)
        }

        private fun append(candidate: SvgFontFamily) {
            val name = candidate.name
            matching.work.lookup(name)
            if (name.isEmpty()) return
            val parts = resources?.resolve(candidate, weight, slant != FontSlant.UPRIGHT)
            if (parts != null) {
                matching.work.probe(parts.size)
                for (part in parts) faces.add(Face(part))
                return
            }
            if (resources != null) matching.work.lookup(name)
            val normalized = if (candidate.quoted) name else name.lowercase()
            val (face, cached) = matchSystemTypeface(SystemTypefaceKey(normalized, candidate.quoted, weight, width, slant))
            if (face == null) return
            val font = if (cached) makeFont(face, cacheVariations = true) else face.use { makeFont(it, cacheVariations = false) }
            faces.add(Face(null, font))
        }

        fun close() {
            for (face in faces) face.font?.close()
        }
    }

    inner class FallbackFonts(
        resources: SvgFontResources?, matching: SvgDocumentFonts, primary: FontList, language: String?,
        private val systemMatch: (String?, FontStyle, Array<String>?, Int) -> Typeface?,
    ) {
        val declared = FontList(resources, matching, primary)
        val work = matching.work
        private val installed = HashMap<Int, Font>()
        private val installedByPoint = HashMap<Int, Font?>()
        private val default = lazy { defaultFont(work) ?: Font(null, size) }
        private val languages = language?.let { arrayOf(it) }
        private val requested = FontStyle.NORMAL.withWeight(weight).withWidth(width).withSlant(slant)
        private val generic by lazy {
            declared.families.firstNotNullOfOrNull { candidate ->
                if (candidate.quoted) return@firstNotNullOfOrNull null
                work.names(candidate.name.length)
                candidate.name.lowercase().takeIf { it in svgGenericFontFamilies }
            }
        }

        fun installed(codePoint: Int): Font? {
            if (codePoint in installedByPoint) return installedByPoint[codePoint]
            work.lookup()
            val face = systemMatch(generic, requested, languages, codePoint)
            val font = if (face != null) face.use { installed.getOrPut(it.uniqueId) { makeFont(it, cacheVariations = false) } }
            else default.value.takeIf { hasGlyph(it, codePoint) }
            installedByPoint[codePoint] = font
            return font
        }

        fun missingFont(): Font = default.value

        fun hasGlyph(font: Font, codePoint: Int): Boolean {
            work.probe()
            return font.getUTF32Glyph(codePoint) != 0.toShort()
        }

        fun close() {
            declared.close()
            for (font in installed.values) font.close()
            if (default.isInitialized()) default.value.close()
        }
    }

    private fun defaultFont(work: SvgFontWork): Font? {
        work.lookup()
        val (fallback, cached) = matchSystemTypeface(SystemTypefaceKey(null, false, weight, width, slant))
        if (fallback == null) return null
        return if (cached) makeFont(fallback, cacheVariations = true) else fallback.use { makeFont(it, cacheVariations = false) }
    }

    private fun makeFont(face: Typeface, cacheVariations: Boolean): Font {
        val axes = variationAxesOf(face, cacheable = cacheVariations)
        if (axes.isEmpty()) return makeFont(face, emptyList())
        val hasItalAxis = axes.any { it.tag == "ital" }
        val coordinates = axes.mapNotNull { axis ->
            val explicit = variations[axis.tag]
            val value = when {
                explicit != null -> explicit
                axis.tag == "wght" && weight != 400 -> weight.toFloat()
                axis.tag == "wdth" && stretchPercent != 100f -> stretchPercent
                axis.tag == "ital" && slant == FontSlant.ITALIC -> 1f
                axis.tag == "slnt" && (slant == FontSlant.OBLIQUE || slant == FontSlant.ITALIC && !hasItalAxis) -> -14f
                axis.tag == "opsz" && opticalSizing -> size
                else -> null
            }
            value?.let { FontVariation(axis.rawTag, it.coerceIn(axis.minValue, axis.maxValue)) }
        }
        if (coordinates.isEmpty()) return makeFont(face, emptyList())
        if (cacheVariations) {
            val varKey = VariedTypefaceKey(
                face.uniqueId,
                coordinates.map { (it._tag.toLong() shl 32) or (it.value.toBits().toLong() and 0xffffffffL) },
            )
            val (entry, cached) = variedTypefaceCache.getOrPutBounded(
                varKey,
                MAX_CACHED_VARIATION_TYPEFACES,
                onDiscard = { discarded -> discarded.typeface?.takeUnless { it.isClosed }?.close() },
            ) {
                val cloned = try {
                    face.makeClone(coordinates.toTypedArray())
                } catch (_: IllegalArgumentException) {
                    null
                }
                CachedTypefaceEntry(cloned)
            }
            val varied = entry.typeface?.takeUnless { it.isClosed } ?: return makeFont(face, emptyList())
            return if (cached) makeFont(varied, coordinates) else varied.use { makeFont(it, coordinates) }
        }
        val varied = try {
            face.makeClone(coordinates.toTypedArray())
        } catch (_: IllegalArgumentException) {
            return makeFont(face, emptyList())
        }
        return varied.use { makeFont(it, coordinates) }
    }

    private fun makeFont(face: Typeface, coordinates: List<FontVariation>): Font {
        val adjustedSize = if (sizeAdjust?.ratio != null && size != 0f) {
            Font(face, 1024f).use { probe ->
                probe.isLinearMetrics = true
                val metric = when (sizeAdjust.metric) {
                    SvgFontMetric.ExHeight -> kotlin.math.abs(probe.metrics.xHeight)
                    SvgFontMetric.CapHeight -> kotlin.math.abs(probe.metrics.capHeight)
                    SvgFontMetric.ChWidth -> probe.measureTextWidth("0")
                    SvgFontMetric.IcWidth -> if (probe.getStringGlyphs("水")[0] == 0.toShort()) probe.size else probe.measureTextWidth("水")
                    SvgFontMetric.IcHeight -> probe.size
                }
                sizeAdjust.usedSize(size, metric / probe.size, MAX_TEXT_FONT_SIZE)
            }
        } else size
        return Font(face, adjustedSize).apply {
            edging = if (optimizeSpeed) FontEdging.ALIAS else FontEdging.ANTI_ALIAS
            isSubpixel = !optimizeSpeed
            isLinearMetrics = geometricPrecision
            setBitmapsEmbedded(true)
            val selected = face.fontStyle
            isEmboldened = synthesizeWeight && weight >= 600 && selected.weight.value < 600 && coordinates.none { it.tag == "wght" }
            if (synthesizeStyle && coordinates.none { it.tag == "slnt" || it.tag == "ital" }) {
                if (obliqueSkew != null) skewX = obliqueSkew
                else if (slant != FontSlant.UPRIGHT && selected.slant == FontSlant.UPRIGHT) skewX = -0.25f
            }
        }
    }
}

internal fun skikoFontWidth(value: String?): Int {
    val pct = svgFontStretchPercent(value)
    return when {
        pct <= 56.25f -> FontWidth.ULTRA_CONDENSED
        pct <= 68.75f -> FontWidth.EXTRA_CONDENSED
        pct <= 81.25f -> FontWidth.CONDENSED
        pct <= 93.75f -> FontWidth.SEMI_CONDENSED
        pct <= 106.25f -> FontWidth.NORMAL
        pct <= 118.75f -> FontWidth.SEMI_EXPANDED
        pct <= 137.5f -> FontWidth.EXPANDED
        pct <= 175f -> FontWidth.EXTRA_EXPANDED
        else -> FontWidth.ULTRA_EXPANDED
    }.value
}

internal class SkikoGlyphRun(
    val font: Font,
    val glyphs: ShortArray,
    val positions: Array<Point?>,
    val clusters: IntArray,
    val begin: Int,
    val end: Int,
    val advance: Float,
) {
    // The run handler returns an independent font. A cache slot and each active layout own one
    // reference; eviction must not close the font while another layout is extracting glyphs.
    private val owners = AtomicInt(1)
    @Volatile private var color: Boolean? = null

    fun retain(): Boolean {
        while (true) {
            val count = owners.load()
            if (count == 0) return false
            if (owners.compareAndSet(count, count + 1)) return true
        }
    }

    fun close() {
        if (owners.addAndFetch(-1) == 0) font.close()
    }

    fun isColor(cache: MutableMap<Int, Boolean>): Boolean = color ?: (font.typeface?.use { face ->
        cache.getOrPut(face.uniqueId) {
            face.tableTags.any { it == "CBDT" || it == "sbix" || it == "COLR" || it == "SVG " }
        }
    } == true).also { color = it }
}

private const val MAX_CACHED_TEXT_UNITS = 256
private const val MAX_CACHED_GLYPH_PATHS = 128

// Only system font runs may be shared. Caller and document font resources stay local to the sample.
private data class SpanKey(
    val content: String, val face: Int, val spec: SkikoTextFont, val level: Int, val language: String?,
)

private class CachedSpan(val key: SpanKey, source: List<SkikoGlyphRun>, start: Int) {
    private val runs = Array(source.size - start) { i -> source[start + i].also { check(it.retain()) } }

    fun appendTo(destination: MutableList<SkikoGlyphRun>): Boolean {
        for (index in runs.indices) {
            if (!runs[index].retain()) {
                for (i in 0 until index) runs[i].close()
                return false
            }
        }
        for (run in runs) destination.add(run)
        return true
    }

    fun release() {
        for (run in runs) run.close()
    }
}

private val shapedSpans = Array(128) { AtomicReference<CachedSpan?>(null) }

internal class SkikoTextShaping(
    private val resources: SvgFontResources?, private val matching: SvgDocumentFonts,
    private val systemMatch: (String?, FontStyle, Array<String>?, Int) -> Typeface? = { family, style, languages, point ->
        FontMgr.default.matchFamilyStyleCharacter(family, style, languages, point)
    },
) {
    private var shaper: Shaper? = null
    private var graphemes: BreakIterator? = null
    private var outlineFont: Font? = null
    private var paths: MutableMap<Short, SkPath?>? = null

    fun span(
        content: String, primary: SkikoTextFont.FontList, spec: SkikoTextFont, level: Int, features: Map<String, Int>,
        destination: MutableList<SkikoGlyphRun>, language: String?,
    ) {
        if (content.isEmpty()) return
        val font = primary.font
        val key = if (resources == null && content.length <= MAX_CACHED_TEXT_UNITS && features.isEmpty() &&
            spec.cacheableFamily && (language?.length ?: 0) <= 64
        ) {
            font.typeface?.use { face -> SpanKey(content, face.uniqueId, spec, level, language) }
        } else null
        val slot = key?.let {
            val hash = it.hashCode()
            shapedSpans[(hash xor (hash ushr 16)) and shapedSpans.lastIndex]
        }
        val cached = slot?.load()
        if (cached != null && cached.key == key && cached.appendTo(destination)) return
        val first = destination.size
        val active = shaper ?: Shaper.makeShapeDontWrapOrReorder().also { shaper = it }
        matching.work.probe(content.length)
        val glyphs = if (primary.unrestricted) font.getStringGlyphs(content) else null
        val fallback = if (glyphs == null || glyphs.any { it == 0.toShort() } || content.any { it.isEmojiSelector() }) {
            spec.FallbackFonts(resources, matching, primary, language, systemMatch)
        } else null
        try {
            val fonts = if (fallback == null) TrivialFontRunIterator(content, font) else {
                val breaks = graphemes ?: BreakIterator.makeCharacterInstance().also { graphemes = it }
                FontMatcher(content, primary, fallback, active, level, language).runs(breaks, glyphs)
            }
            active.shapeSvgSpan(content, level, features, destination, language, fonts)
        } finally {
            fallback?.close()
        }
        if (slot == null || destination.size - first !in 1..8) return
        var glyphCount = 0
        for (i in first until destination.size) {
            glyphCount += destination[i].glyphs.size
            if (glyphCount > MAX_CACHED_TEXT_UNITS) return
        }
        slot.exchange(CachedSpan(key, destination, first))?.release()
    }

    // The same shaped font can supply hundreds of placed clusters. Keep its outlines
    // only until the next font or the end of this layout; never share native paths.
    fun outline(font: Font, glyph: Short): SkPath? {
        val cache = paths ?: HashMap<Short, SkPath?>().also { paths = it }
        if (outlineFont != font) {
            clearPaths()
            outlineFont = font
        }
        cache[glyph]?.let { return it }
        if (cache.containsKey(glyph)) return null
        if (cache.size >= MAX_CACHED_GLYPH_PATHS) clearPaths()
        return font.getPath(glyph).also { cache[glyph] = it }
    }

    private fun clearPaths() {
        val cache = paths ?: return
        for (path in cache.values) path?.close()
        cache.clear()
    }

    fun close() {
        clearPaths()
        graphemes?.close()
        shaper?.close()
    }
}

/** Keep each directional span intact while HarfBuzz resolves joining, marks and ligatures. */
private fun Shaper.shapeSvgSpan(
    content: String,
    level: Int,
    features: Map<String, Int>,
    destination: MutableList<SkikoGlyphRun>,
    language: String?,
    resolvedFonts: Iterator<FontRun?>,
) {
    val options = if (features.isEmpty()) ShapingOptions.DEFAULT else {
        ShapingOptions.DEFAULT.withFeatures(features.map { (tag, value) -> FontFeature(tag, value) }.toTypedArray())
    }
    val handler = object : RunHandler {
        override fun beginLine() = Unit
        override fun runInfo(info: RunInfo?) = Unit
        override fun commitRunInfo() = Unit
        override fun runOffset(info: RunInfo?): Point = Point.ZERO
        override fun commitLine() = Unit

        override fun commitRun(info: RunInfo?, glyphs: ShortArray?, positions: Array<Point?>?, clusters: IntArray?) {
            if (info == null || glyphs == null || positions == null || clusters == null) return
            require(info.advanceX.isFinite()) { "Invalid SVG text advance" }
            destination.add(SkikoGlyphRun(info.font, glyphs, positions, clusters, info.rangeBegin, info.rangeEnd, info.advanceX))
        }
    }
    val lang = language?.takeIf(String::isNotEmpty) ?: "und"
    val bidi = TrivialBidiRunIterator(content, level)
    val langIter = TrivialLanguageRunIterator(content, lang)
    if (isPlainLatinAscii(content)) {
        shape(
            content, resolvedFonts, bidi, TrivialScriptRunIterator(content, "Latn"),
            langIter, options, Float.POSITIVE_INFINITY, handler,
        )
    } else {
        ManagedString(content).use { text ->
            HbIcuScriptRunIterator(text, false).use { scripts ->
                shape(text, resolvedFonts, bidi, scripts, langIter, options, Float.POSITIVE_INFINITY, handler)
            }
        }
    }
}

private fun isPlainLatinAscii(content: String): Boolean {
    var hasLetter = false
    for (i in content.indices) {
        val c = content[i].code
        if (c < 0x20 || c > 0x7E) return false
        if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code) hasLetter = true
    }
    return hasLetter
}

// CSS Fonts 4 §5.2–5.3. Match whole extended grapheme clusters, but pass one
// directional span to HarfBuzz so that adjacent clusters retain their shaping context.
private class FontMatcher(
    private val text: String,
    private val primary: SkikoTextFont.FontList,
    private val fallback: SkikoTextFont.FallbackFonts,
    private val shaper: Shaper,
    private val level: Int,
    private val language: String?,
) {
    private val scalarMatches = HashMap<Int, Font>()
    private var lastInstalled: Font? = null
    private val runs = ArrayList<FontRun>()
    private var current: Font? = null

    private fun select(start: Int, font: Font) {
        val previous = current
        if (previous != null && previous !== font) runs.add(FontRun(start, previous))
        current = font
    }

    fun runs(breaks: BreakIterator, glyphs: ShortArray?): Iterator<FontRun> {
        breaks.setText(text)
        var start = breaks.first()
        var glyph = 0
        while (start < text.length) {
            var end = breaks.next()
            while (end < text.length && svgTextKeepsZwjTogether(text, end)) end = breaks.next()
            // ICU and FontRun use UTF-16 boundaries, whereas getStringGlyphs returns
            // one cmap result per Unicode scalar, including default-ignorable controls.
            var offset = start
            var base = -1
            var missing = glyphs == null
            var selector = false
            while (offset < end) {
                val point = svgFontCodePointAt(text, offset)
                if (text[offset].isEmojiSelector()) selector = true
                else if (!point.isDefaultIgnorable()) {
                    if (base < 0) base = point
                    if (glyphs != null && glyphs[glyph] == 0.toShort()) missing = true
                }
                offset += point.utf16Size()
                glyph++
            }
            // A bidi control is not a glyph. Keep it in the run and never let it
            // select a substitute font or change an adjacent space's advance.
            if (base >= 0) {
                when {
                    !missing && !selector -> select(start, primary.font)
                    start + base.utf16Size() == end -> select(start, matchCharacter(base))
                    else -> matchCluster(start, end, base, selector)
                }
            }
            start = end
        }
        runs.add(FontRun(text.length, current ?: primary.font))
        return runs.iterator()
    }

    private fun matchCharacter(point: Int): Font = scalarMatches.getOrPut(point) {
        var index = 0
        while (true) {
            val face = fallback.declared.faceAt(index++) ?: break
            val font = face.resolve(point, fallback.work) ?: continue
            if (fallback.hasGlyph(font, point)) return@getOrPut font
        }
        if (!point.isPrivateUse()) {
            lastInstalled?.let { if (fallback.hasGlyph(it, point)) return@getOrPut it }
            fallback.installed(point)?.let {
                lastInstalled = it
                return@getOrPut it
            }
        }
        if (primary.unrestricted) primary.font else fallback.missingFont()
    }

    private fun matchCluster(start: Int, end: Int, base: Int, selector: Boolean) {
        var best: Font? = null
        var longest = start
        var index = 0
        val composition = if (!selector && !CharProperties.codePointHasBinaryProperty(base, CharProperties.NFC_INERT)) {
            text.substring(start, end)
        } else null
        while (true) {
            val face = fallback.declared.faceAt(index++) ?: break
            val font = face.resolve(base, fallback.work) ?: continue
            val after = coveredUntil(font, start, end, face)
            if (after == end || composition != null && inRange(face, start, end) && composes(font, composition)) {
                return select(start, font)
            }
            if (after > longest) {
                best = font
                longest = after
            }
        }
        if (!base.isPrivateUse()) {
            // A platform's preferred face for the base may lack a mark even
            // when no declared font supports the base. Follow the platform
            // face's own gap, and keep trying later marks if that face stalls.
            var offset = start
            while (offset < end) {
                val point = svgFontCodePointAt(text, offset)
                val next = offset + point.utf16Size()
                if (!point.isDefaultIgnorable() && !point.isPrivateUse()) {
                    val font = fallback.installed(point)
                    if (font != null) {
                        val after = coveredUntil(font, start, end)
                        if (after == end || composition != null && composes(font, composition)) return select(start, font)
                        if (after > next) {
                            offset = after
                            continue
                        }
                    }
                }
                offset = next
            }
        }
        // CSS Fonts §5.3 step 3: keep the longest declared prefix and
        // independently match the remaining characters, not their .notdef glyphs.
        if (best != null) select(start, best)
        var offset = longest
        while (offset < end) {
            val point = svgFontCodePointAt(text, offset)
            if (!point.isDefaultIgnorable()) select(offset, matchCharacter(point))
            offset += point.utf16Size()
        }
    }

    private fun inRange(face: SkikoTextFont.Face, start: Int, end: Int): Boolean {
        if (!face.restricted) return true
        var offset = start
        while (offset < end) {
            val point = svgFontCodePointAt(text, offset)
            if (!point.isDefaultIgnorable() && !face.covers(point, fallback.work)) return false
            offset += point.utf16Size()
        }
        return true
    }

    private fun coveredUntil(font: Font, start: Int, end: Int, face: SkikoTextFont.Face? = null): Int {
        var offset = start
        while (offset < end) {
            fallback.work.probe()
            val point = svgFontCodePointAt(text, offset)
            val next = offset + point.utf16Size()
            if (!point.isDefaultIgnorable()) {
                if (face != null && !face.covers(point, fallback.work)) return offset
                val hasBase = font.getUTF32Glyph(point) != 0.toShort()
                if (next < end && text[next].isEmojiSelector()) {
                    if (!fallback.work.supportsSequence(font, point, text[next].code, hasBase)) return if (hasBase) next else offset
                } else if (!hasBase) return offset
            }
            offset = next
        }
        return end
    }

    // A font with the precomposed glyph need not have a cmap entry for each
    // decomposed character. Ask the same shaper that will render the span.
    private fun composes(font: Font, cluster: String): Boolean {
        fallback.work.probe(cluster.length)
        val probe = ArrayList<SkikoGlyphRun>(1)
        try {
            shaper.shapeSvgSpan(cluster, level, emptyMap(), probe, language, TrivialFontRunIterator(cluster, font))
            val glyph = probe.singleOrNull()?.glyphs?.singleOrNull() ?: return false
            return glyph != 0.toShort()
        } finally {
            for (run in probe) run.close()
        }
    }
}

private fun Int.utf16Size(): Int = if (this > 0xffff) 2 else 1

private fun Int.isDefaultIgnorable(): Boolean = this >= 0xAD &&
    CharProperties.codePointHasBinaryProperty(this, CharProperties.DEFAULT_IGNORABLE_CODE_POINT)

private fun Int.isPrivateUse(): Boolean = this in 0xE000..0xF8FF || this in 0xF0000..0xFFFFD || this in 0x100000..0x10FFFD

// CSS Fonts 4, font-variant-emoji: only the two presentation selectors affect
// font selection. Other selectors are left in the cluster for the selected font.
private fun Char.isEmojiSelector(): Boolean = this == '\uFE0E' || this == '\uFE0F'

/** Skiko 0.156 returns UTF-16 from JVM RunHandler and UTF-8 from Native and Web RunHandler. */
internal fun skikoTextOffsets(text: String, end: Int): IntArray? {
    if (end == text.length || end < 0) return null
    var utf8Length = 0
    var index = 0
    while (index < text.length) {
        val char = text[index++]
        utf8Length += when {
            char.code < 0x80 -> 1
            char.code < 0x800 -> 2
            char in '\uD800'..'\uDBFF' && index < text.length && text[index] in '\uDC00'..'\uDFFF' -> {
                index++
                4
            }
            else -> 3
        }
    }
    if (utf8Length == text.length) return null
    val offsets = IntArray(maxOf(end, utf8Length) + 1)
    var byte = 0
    var unit = 0
    while (unit < text.length) {
        val start = unit
        val char = text[unit++]
        val size = when {
            char.code < 0x80 -> 1
            char.code < 0x800 -> 2
            char in '\uD800'..'\uDBFF' && unit < text.length && text[unit] in '\uDC00'..'\uDFFF' -> {
                unit++
                4
            }
            else -> 3
        }
        repeat(size) { offsets[byte++] = start }
    }
    while (byte < offsets.size) offsets[byte++] = text.length
    return offsets
}
