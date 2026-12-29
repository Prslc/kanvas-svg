package io.github.yukonga.kanvassvg

import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.graphics.text.TextRunShaper
import android.os.Build
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private const val MAX_ANDROID_TYPEFACE_CACHE = 64
private const val MAX_ANDROID_NAMED_TYPEFACE_CACHE = 128

private data class SystemTypefaceChoiceKey(
    val family: String?,
    val quoted: Boolean,
    val weight: Int,
    val italic: Boolean,
    val synthesizeWeight: Boolean,
    val synthesizeStyle: Boolean,
)

private val systemTypefaceChoiceCache = ConcurrentHashMap<SystemTypefaceChoiceKey, AndroidTypefaceChoice>()
private val namedTypefaceCache = ConcurrentHashMap<String, Any>()
private val MISSING_TYPEFACE = Any()

internal class AndroidTypefaceChoice(
    val typeface: Typeface,
    val variationAxes: Set<String>?,
    val source: SvgResolvedFont? = null,
)

internal actual class SvgResolvedFont(
    private val family: FontFamily,
    private val font: Font,
    val intrinsicWeight: Int,
    val intrinsicItalic: Boolean,
    val variationAxes: Set<String>,
    defaultTypeface: Typeface,
    private val defaultWeight: Int,
    private val defaultItalic: Boolean,
) {
    private val defaultChoice = AndroidTypefaceChoice(defaultTypeface, variationAxes, this)
    // Paint.hasGlyph includes Android's system fallback chain. A glyph from
    // there must not preempt a later declared family or another unicode range.
    private val cmap by lazy { font.buffer.characterMap(font.ttcIndex) }

    fun hasGlyph(point: Int, paint: Paint): Boolean = cmap?.contains(point) ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val text = String(Character.toChars(point))
        val shaped = TextRunShaper.shapeTextRun(text, 0, text.length, 0, text.length, 0f, 0f, false, paint)
        shaped.glyphCount() > 0 && shaped.getGlyphId(0) != 0 && shaped.getFont(0).sourceIdentifier == font.sourceIdentifier
    } else paint.hasGlyph(String(Character.toChars(point)))

    fun select(
        weight: Int,
        italic: Boolean,
        synthesizeWeight: Boolean,
        synthesizeStyle: Boolean,
    ): AndroidTypefaceChoice {
        val effWeight = if (!synthesizeWeight && weight >= 600 && intrinsicWeight < 600 && "wght" !in variationAxes) {
            intrinsicWeight
        } else weight
        val effItalic = if (!synthesizeStyle && italic && !intrinsicItalic && "ital" !in variationAxes && "slnt" !in variationAxes) {
            false
        } else italic
        if (effWeight == defaultWeight && effItalic == defaultItalic) return defaultChoice
        val slant = if (effItalic) FontStyle.FONT_SLANT_ITALIC else FontStyle.FONT_SLANT_UPRIGHT
        val tf = Typeface.CustomFallbackBuilder(family).setStyle(FontStyle(effWeight, slant)).build()
        return AndroidTypefaceChoice(tf, variationAxes, this)
    }
}

internal actual fun svgLoadFont(bytes: ByteArray, weight: Int, italic: Boolean): SvgResolvedFont? = try {
    val buffer = ByteBuffer.allocateDirect(bytes.size)
    buffer.put(bytes).rewind()
    val font = Font.Builder(buffer).build()
    val axes = sfntVariationAxes(buffer, font.ttcIndex)
    val family = FontFamily.Builder(font).build()
    val slant = if (italic) FontStyle.FONT_SLANT_ITALIC else FontStyle.FONT_SLANT_UPRIGHT
    val defaultTypeface = Typeface.CustomFallbackBuilder(family).setStyle(FontStyle(weight, slant)).build()
    SvgResolvedFont(
        family = family,
        font = font,
        intrinsicWeight = font.style.weight,
        intrinsicItalic = font.style.slant == FontStyle.FONT_SLANT_ITALIC,
        variationAxes = axes,
        defaultTypeface = defaultTypeface,
        defaultWeight = weight,
        defaultItalic = italic,
    )
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

// Android owns the native Typeface and its backing buffer through their Java references.
internal actual fun SvgResolvedFont.releaseSvgFont() = Unit

internal fun textTypeface(
    family: String?,
    weight: Int,
    italic: Boolean,
    synthesizeWeight: Boolean,
    synthesizeStyle: Boolean,
    resources: SvgFontResources?,
    matching: SvgDocumentFonts,
): AndroidTypefaceChoice {
    var genericAliasBase: Typeface? = null
    for (candidate in matching.families(family)) {
        textTypeface(candidate, weight, italic, synthesizeWeight, synthesizeStyle, resources, matching)?.let { return it }
        if (!candidate.quoted && genericAliasBase == null) {
            val lower = candidate.name.lowercase(Locale.ROOT)
            if (lower == "arial" || lower == "helvetica") genericAliasBase = Typeface.SANS_SERIF
        }
    }
    matching.work.lookup()
    return selectSystemTypeface(genericAliasBase ?: Typeface.DEFAULT, weight, italic, synthesizeWeight, synthesizeStyle)
}

internal fun textTypeface(
    candidate: SvgFontFamily,
    weight: Int,
    italic: Boolean,
    synthesizeWeight: Boolean,
    synthesizeStyle: Boolean,
    resources: SvgFontResources?,
    matching: SvgDocumentFonts,
): AndroidTypefaceChoice? {
    matching.work.lookup(candidate.name)
    resources?.resolve(candidate, weight, italic)?.let { parts ->
        return parts.firstNotNullOfOrNull { part ->
            if (part.covers(' '.code, matching.work)) part.face?.select(weight, italic, synthesizeWeight, synthesizeStyle) else null
        }
    }
    if (resources != null) matching.work.lookup(candidate.name)
    val name = candidate.name.lowercase(Locale.ROOT)
    val key = SystemTypefaceChoiceKey(name, candidate.quoted, weight, italic, synthesizeWeight, synthesizeStyle)
    systemTypefaceChoiceCache[key]?.let { return it }
    val system = if (candidate.quoted) namedTypeface(name) else when (name) {
        "sans-serif", "system-ui" -> Typeface.SANS_SERIF
        "serif" -> Typeface.SERIF
        "monospace" -> Typeface.MONOSPACE
        else -> namedTypeface(name)
    }
    return system?.let { base ->
        selectSystemTypeface(base, weight, italic, synthesizeWeight, synthesizeStyle).also { choice ->
            if (systemTypefaceChoiceCache.size >= MAX_ANDROID_TYPEFACE_CACHE) {
                systemTypefaceChoiceCache.clear()
            }
            systemTypefaceChoiceCache.putIfAbsent(key, choice)
        }
    }
}

private fun selectSystemTypeface(
    base: Typeface,
    weight: Int,
    italic: Boolean,
    synthesizeWeight: Boolean,
    synthesizeStyle: Boolean,
): AndroidTypefaceChoice {
    val defaultKey = when {
        base === Typeface.DEFAULT -> SystemTypefaceChoiceKey(null, false, weight, italic, synthesizeWeight, synthesizeStyle)
        base === Typeface.SANS_SERIF -> SystemTypefaceChoiceKey("sans-serif", false, weight, italic, synthesizeWeight, synthesizeStyle)
        else -> null
    }
    if (defaultKey != null) {
        systemTypefaceChoiceCache[defaultKey]?.let { return it }
    }
    var tf = Typeface.create(base, weight, italic)
    var axes: Set<String>? = null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        ((!synthesizeWeight && weight >= 600) || (!synthesizeStyle && italic))
    ) {
        val probe = Paint().apply {
            typeface = tf
            textSize = 16f
        }
        val shaped = TextRunShaper.shapeTextRun(" ", 0, 1, 0, 1, 0f, 0f, false, probe)
        if (shaped.glyphCount() > 0) {
            val matched = shaped.getFont(0)
            val fvar = sfntVariationAxes(matched.buffer, matched.ttcIndex)
            axes = fvar
            val effWeight = if (!synthesizeWeight && weight >= 600 && matched.style.weight < 600 && "wght" !in fvar) {
                matched.style.weight
            } else weight
            val effItalic = if (!synthesizeStyle && italic &&
                matched.style.slant == FontStyle.FONT_SLANT_UPRIGHT && "ital" !in fvar && "slnt" !in fvar
            ) {
                false
            } else italic
            if (effWeight != weight || effItalic != italic) {
                tf = Typeface.create(base, effWeight, effItalic)
            }
        }
    }
    val choice = AndroidTypefaceChoice(tf, axes)
    if (defaultKey != null) {
        if (systemTypefaceChoiceCache.size >= MAX_ANDROID_TYPEFACE_CACHE) {
            systemTypefaceChoiceCache.clear()
        }
        systemTypefaceChoiceCache.putIfAbsent(defaultKey, choice)
    }
    return choice
}

internal actual fun svgHasFontFamily(family: String): Boolean = namedTypeface(family.lowercase(Locale.ROOT)) != null

private val defaultSansAliasNames = setOf("sans-serif", "roboto")

private fun namedTypeface(name: String): Typeface? {
    namedTypefaceCache[name]?.let { return it as? Typeface }
    val typeface = Typeface.create(name, Typeface.NORMAL)
    val resolved = if (typeface != Typeface.DEFAULT) typeface
    else if (name in defaultSansAliasNames) Typeface.SANS_SERIF else null
    if (namedTypefaceCache.size >= MAX_ANDROID_NAMED_TYPEFACE_CACHE) {
        namedTypefaceCache.clear()
    }
    namedTypefaceCache.putIfAbsent(name, resolved ?: MISSING_TYPEFACE)
    return resolved
}

private fun ByteBuffer.u16(offset: Int): Int =
    ((get(offset).toInt() and 0xff) shl 8) or (get(offset + 1).toInt() and 0xff)

private fun ByteBuffer.u32(offset: Int): Long =
    ((get(offset).toLong() and 0xff) shl 24) or
        ((get(offset + 1).toLong() and 0xff) shl 16) or
        ((get(offset + 2).toLong() and 0xff) shl 8) or
        (get(offset + 3).toLong() and 0xff)

private fun ByteBuffer.tag(offset: Int): String = String(
    charArrayOf(
        (get(offset).toInt() and 0xff).toChar(),
        (get(offset + 1).toInt() and 0xff).toChar(),
        (get(offset + 2).toInt() and 0xff).toChar(),
        (get(offset + 3).toInt() and 0xff).toChar(),
    ),
)

private fun ByteBuffer.sfntTable(ttcIndex: Int, name: String): IntRange? {
    val limit = limit()
    if (limit < 12) return null
    val dirOffset = if (tag(0) == "ttcf") {
        if (limit < 16 || ttcIndex < 0) return null
        val entry = 12L + ttcIndex * 4L
        if (ttcIndex >= u32(8) || entry + 4 > limit) return null
        val dir = u32(entry.toInt())
        if (dir + 12 > limit) return null
        dir.toInt()
    } else 0
    for (index in 0 until u16(dirOffset + 4)) {
        val record = dirOffset + 12L + index * 16
        if (record + 16 > limit) return null
        val start = record.toInt()
        if (tag(start) != name) continue
        val offset = u32(start + 8)
        val end = offset + u32(start + 12)
        return if (end <= limit) offset.toInt() until end.toInt() else null
    }
    return null
}

// Android 29–30 expose neither the selected font of a text run nor a
// per-font glyph lookup. Read the Unicode subtable directly, without a copy.
private fun ByteBuffer.characterMap(ttcIndex: Int): AndroidCharacterMap? {
    val table = sfntTable(ttcIndex, "cmap") ?: return null
    val size = table.last + 1 - table.first
    if (size < 4) return null
    val records = u16(table.first + 2)
    if (records > (size - 4) / 8) return null
    var bmp: AndroidCharacterMap? = null
    for (index in 0 until records) {
        val record = table.first + 4 + 8 * index
        val platform = u16(record)
        val encoding = u16(record + 2)
        if (platform != 0 && !(platform == 3 && (encoding == 1 || encoding == 10))) continue
        val offset = u32(record + 4)
        if (offset + 16 > size) continue
        val start = table.first + offset.toInt()
        when (val format = u16(start)) {
            4 -> {
                val length = u16(start + 2)
                val count = u16(start + 6) / 2
                if (offset + length <= size && 16 + count * 8 <= length) {
                    bmp = AndroidCharacterMap(this, start, format, count, start + length)
                }
            }
            12, 13 -> {
                val length = u32(start + 4)
                val count = u32(start + 12)
                if (offset + length <= size && 16 + count * 12 <= length) {
                    return AndroidCharacterMap(this, start, format, count.toInt(), start + length.toInt())
                }
            }
        }
    }
    return bmp
}

private class AndroidCharacterMap(
    private val data: ByteBuffer, private val start: Int, private val format: Int, private val count: Int, private val end: Int,
) {
    fun contains(point: Int): Boolean {
        var low = 0
        var high = count
        while (low < high) {
            val mid = (low + high) ushr 1
            val last = if (format == 4) data.u16(start + 14 + mid * 2).toLong() else data.u32(start + 20 + mid * 12)
            if (last < point) low = mid + 1 else high = mid
        }
        if (low == count) return false
        if (format != 4) {
            val group = start + 16 + low * 12
            val first = data.u32(group)
            return first <= point && (data.u32(group + 8) != 0L || format == 12 && first < point)
        }
        val segment = start + 16 + 2 * (count + low)
        val first = data.u16(segment)
        if (point < first) return false
        val delta = data.u16(segment + count * 2)
        val offset = segment + count * 4
        val range = data.u16(offset)
        if (range == 0) return ((point + delta) and 0xffff) != 0
        val glyph = offset.toLong() + range + 2 * (point - first)
        if (glyph + 2 > end) return false
        val id = data.u16(glyph.toInt())
        return id != 0 && ((id + delta) and 0xffff) != 0
    }
}

internal fun sfntVariationAxes(buffer: ByteBuffer, ttcIndex: Int = 0): Set<String> {
    val table = buffer.sfntTable(ttcIndex, "fvar") ?: return emptySet()
    val fvarOffset = table.first
    val fvarLength = table.last + 1 - table.first
    if (fvarLength < 16) return emptySet()
    val axesArrayOffset = buffer.u16(fvarOffset + 4)
    val axisCount = buffer.u16(fvarOffset + 8).coerceAtMost(64)
    val axisSize = buffer.u16(fvarOffset + 10)
    if (axisSize < 20 || axesArrayOffset >= fvarLength) return emptySet()
    val fvarEnd = fvarOffset.toLong() + fvarLength.toLong()
    return buildSet {
        for (i in 0 until axisCount) {
            val axisPos = fvarOffset.toLong() + axesArrayOffset.toLong() + i.toLong() * axisSize.toLong()
            if (axisPos + 4L > fvarEnd) break
            add(buffer.tag(axisPos.toInt()))
        }
    }
}
