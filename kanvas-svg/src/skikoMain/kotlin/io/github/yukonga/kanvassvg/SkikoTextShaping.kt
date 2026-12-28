@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.yukonga.kanvassvg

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
import org.jetbrains.skia.Point
import org.jetbrains.skia.Typeface
import org.jetbrains.skia.impl.use
import org.jetbrains.skia.shaper.FontMgrRunIterator
import org.jetbrains.skia.shaper.HbIcuScriptRunIterator
import org.jetbrains.skia.shaper.RunHandler
import org.jetbrains.skia.shaper.RunInfo
import org.jetbrains.skia.shaper.Shaper
import org.jetbrains.skia.shaper.ShapingOptions
import org.jetbrains.skia.shaper.TrivialBidiRunIterator
import org.jetbrains.skia.shaper.TrivialFontRunIterator
import org.jetbrains.skia.shaper.TrivialLanguageRunIterator
import org.jetbrains.skia.shaper.TrivialScriptRunIterator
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

    fun makeFont(resources: SvgFontResources?): Font {
        require(size in 0f..MAX_TEXT_FONT_SIZE) { "SVG text font size exceeds its limit" }
        for (candidate in family?.let(::svgFontFamilies).orEmpty()) {
            makeFont(candidate, resources)?.let { return it }
        }
        val (fallback, cached) = matchSystemTypeface(SystemTypefaceKey(null, false, weight, width, slant))
        if (fallback == null) throw IllegalArgumentException("No usable font is available for SVG text")
        return if (cached) makeFont(fallback, cacheVariations = true) else fallback.use { makeFont(it, cacheVariations = false) }
    }

    fun makeFont(candidate: SvgFontFamily, resources: SvgFontResources?): Font? {
        val name = candidate.name
        if (name.isEmpty()) return null
        resources?.resolve(candidate, weight, slant != FontSlant.UPRIGHT)?.let { return makeFont(it, cacheVariations = false) }
        val normalized = if (candidate.quoted) name else name.lowercase()
        val (face, cached) = matchSystemTypeface(SystemTypefaceKey(normalized, candidate.quoted, weight, width, slant))
        if (face == null) return null
        return if (cached) makeFont(face, cacheVariations = true) else face.use { makeFont(it, cacheVariations = false) }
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
    private var color: Boolean? = null

    fun isColor(cache: MutableMap<Int, Boolean>): Boolean = color ?: (font.typeface?.use { face ->
        cache.getOrPut(face.uniqueId) {
            face.tableTags.any { it == "CBDT" || it == "sbix" || it == "COLR" || it == "SVG " }
        }
    } == true).also { color = it }
}

/** Keep each directional span intact while HarfBuzz resolves joining, marks and ligatures. */
internal fun Shaper.shapeSvgSpan(
    content: String,
    font: Font,
    level: Int,
    features: Map<String, Int>,
    destination: MutableList<SkikoGlyphRun>,
    language: String?,
) {
    // The native iterator already selects the platform default manager. Passing it explicitly
    // through the Skiko 0.156.1 JVM binding misinterprets its native pointer as a JNI reference.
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
    if (content.isEmpty()) return
    val covered = fontCoversWithoutFallback(font, content)
    if (covered) {
        val trivialFonts = TrivialFontRunIterator(content, font)
        val bidi = TrivialBidiRunIterator(content, level)
        val langIter = TrivialLanguageRunIterator(content, lang)
        if (isPlainLatinAscii(content)) {
            shape(
                content, trivialFonts, bidi, TrivialScriptRunIterator(content, "Latn"),
                langIter, options, Float.POSITIVE_INFINITY, handler,
            )
        } else {
            ManagedString(content).use { text ->
                HbIcuScriptRunIterator(text, false).use { scripts ->
                    shape(
                        text, trivialFonts, bidi, scripts,
                        langIter, options, Float.POSITIVE_INFINITY, handler,
                    )
                }
            }
        }
        return
    }
    ManagedString(content).use { text ->
        FontMgrRunIterator(text, false, font, options).use { fonts ->
            HbIcuScriptRunIterator(text, false).use { scripts ->
                shape(
                    text, fonts, TrivialBidiRunIterator(content, level), scripts,
                    TrivialLanguageRunIterator(content, lang),
                    options, Float.POSITIVE_INFINITY, handler,
                )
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

private fun fontCoversWithoutFallback(font: Font, content: String): Boolean {
    if (content.isEmpty()) return true
    for (i in content.indices) {
        val c = content[i]
        // Surrogates, variation selectors, ZWJ, keycap, and BMP emoji/symbol blocks may require font fallback.
        if (c.isSurrogate() ||
            c in '\uFE00'..'\uFE0F' ||
            c == '\u200D' ||
            c == '\u20E3' ||
            c in '\u2300'..'\u27BF' ||
            c in '\u2B00'..'\u2BFF' ||
            c == '\u3030' || c == '\u303D' || c == '\u3297' || c == '\u3299'
        ) return false
    }
    val glyphs = font.getStringGlyphs(content)
    if (glyphs.size != content.length) return false
    for (i in glyphs.indices) {
        if (glyphs[i] == 0.toShort()) return false
    }
    return true
}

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
