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
)

internal actual class SvgResolvedFont(
    private val family: FontFamily,
    val intrinsicWeight: Int,
    val intrinsicItalic: Boolean,
    val variationAxes: Set<String>,
    private val defaultTypeface: Typeface,
    private val defaultWeight: Int,
    private val defaultItalic: Boolean,
) {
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
        val tf = if (effWeight == defaultWeight && effItalic == defaultItalic) {
            defaultTypeface
        } else {
            val slant = if (effItalic) FontStyle.FONT_SLANT_ITALIC else FontStyle.FONT_SLANT_UPRIGHT
            Typeface.CustomFallbackBuilder(family).setStyle(FontStyle(effWeight, slant)).build()
        }
        return AndroidTypefaceChoice(tf, variationAxes)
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
): AndroidTypefaceChoice {
    var genericAliasBase: Typeface? = null
    for (candidate in family?.let(::svgFontFamilies).orEmpty()) {
        textTypeface(candidate, weight, italic, synthesizeWeight, synthesizeStyle, resources)?.let { return it }
        if (!candidate.quoted && genericAliasBase == null) {
            val lower = candidate.name.lowercase(Locale.ROOT)
            if (lower == "arial" || lower == "helvetica") genericAliasBase = Typeface.SANS_SERIF
        }
    }
    return selectSystemTypeface(genericAliasBase ?: Typeface.DEFAULT, weight, italic, synthesizeWeight, synthesizeStyle)
}

internal fun textTypeface(
    candidate: SvgFontFamily,
    weight: Int,
    italic: Boolean,
    synthesizeWeight: Boolean,
    synthesizeStyle: Boolean,
    resources: SvgFontResources?,
): AndroidTypefaceChoice? {
    resources?.resolve(candidate, weight, italic)?.let {
        return it.select(weight, italic, synthesizeWeight, synthesizeStyle)
    }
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

internal fun sfntVariationAxes(buffer: ByteBuffer, ttcIndex: Int = 0): Set<String> {
    val limit = buffer.limit()
    if (limit < 12) return emptySet()
    val dirOffset = if (buffer.tag(0) == "ttcf") {
        if (limit < 16 || ttcIndex < 0) return emptySet()
        val numFonts = buffer.u32(8)
        val entryOffset = 12L + ttcIndex.toLong() * 4L
        if (ttcIndex.toLong() >= numFonts || entryOffset + 4L > limit) return emptySet()
        val dir = buffer.u32(entryOffset.toInt())
        if (dir + 12L > limit) return emptySet()
        dir.toInt()
    } else 0
    val numTables = buffer.u16(dirOffset + 4)
    val recordsStart = dirOffset.toLong() + 12L
    var fvarOffset = -1
    var fvarLength = 0
    for (i in 0 until numTables) {
        val rec = recordsStart + i.toLong() * 16L
        if (rec + 16L > limit) break
        val recInt = rec.toInt()
        if (buffer.tag(recInt) == "fvar") {
            val off = buffer.u32(recInt + 8)
            val len = buffer.u32(recInt + 12)
            if (off >= 0L && len >= 16L && off + len <= limit) {
                fvarOffset = off.toInt()
                fvarLength = len.toInt()
            }
            break
        }
    }
    if (fvarOffset < 0) return emptySet()
    val axesArrayOffset = buffer.u16(fvarOffset + 4)
    val axisCount = buffer.u16(fvarOffset + 8).coerceAtMost(64)
    val axisSize = buffer.u16(fvarOffset + 10)
    if (axisSize < 20 || axesArrayOffset >= fvarLength) return emptySet()
    val fvarEnd = fvarOffset.toLong() + fvarLength.toLong()
    return buildSet {
        for (i in 0 until axisCount) {
            val axisPos = fvarOffset.toLong() + axesArrayOffset.toLong() + i.toLong() * axisSize.toLong()
            if (axisPos + 4L > fvarEnd || axisPos + 4L > limit) break
            add(buffer.tag(axisPos.toInt()))
        }
    }
}
