package io.github.yukonga.kanvassvg

import org.jetbrains.skia.Font
import org.jetbrains.skia.impl.use

// An isolated selector's glyph ID says nothing about support for the sequence.
// OpenType cmap format 14 describes both default glyphs and explicit alternatives.
internal fun SvgFontWork.supportsSequence(font: Font, base: Int, selector: Int, hasBase: Boolean): Boolean = font.typeface?.use { face ->
    variationMap(face.uniqueId) {
        face.getTableData("cmap")?.use { table ->
            readCmap(table.size)
            variationMap(table.bytes)
        }
    }?.supports(base, selector, hasBase) == true
} == true

private fun variationMap(bytes: ByteArray): VariationMap? {
    if (bytes.size < 4) return null
    val records = bytes.uint16(2)
    if (records > (bytes.size - 4) / 8) return null
    for (index in 0 until records) {
        val record = 4 + index * 8
        if (bytes.uint16(record) != 0 || bytes.uint16(record + 2) != 5) continue
        val start = bytes.int32(record + 4)
        if (start !in 0..(bytes.size - 10) || bytes.uint16(start) != 14) return null
        val length = bytes.int32(start + 2)
        if (length !in 10..(bytes.size - start)) return null
        return VariationMap(bytes, start, length)
    }
    return null
}

private class VariationMap(private val bytes: ByteArray, private val start: Int, private val length: Int) : SvgVariationMap {
    override fun supports(base: Int, selector: Int, hasBase: Boolean): Boolean {
        val record = floorRecord(6, 11, selector)
        if (record < 0 || bytes.uint24(record) != selector) return false
        val defaults = floorRecord(bytes.int32(record + 3), 4, base)
        if (defaults >= 0 && base - bytes.uint24(defaults) <= (bytes[defaults + 3].toInt() and 255)) return hasBase
        val alternate = floorRecord(bytes.int32(record + 7), 5, base)
        return alternate >= 0 && bytes.uint24(alternate) == base && bytes.uint16(alternate + 3) != 0
    }

    // All three record arrays are sorted by an initial uint24. Offsets are
    // relative to this subtable and zero means the array is absent.
    private fun floorRecord(offset: Int, stride: Int, key: Int): Int {
        if (offset !in 1..(length - 4)) return -1
        var high = bytes.int32(start + offset)
        if (high !in 1..((length - offset - 4) / stride)) return -1
        val first = start + offset + 4
        var low = 0
        while (low < high) {
            val mid = (low + high) ushr 1
            if (bytes.uint24(first + mid * stride) <= key) low = mid + 1 else high = mid
        }
        return if (low == 0) -1 else first + (low - 1) * stride
    }
}

private fun ByteArray.uint16(at: Int): Int = ((this[at].toInt() and 255) shl 8) or (this[at + 1].toInt() and 255)
private fun ByteArray.uint24(at: Int): Int = (uint16(at) shl 8) or (this[at + 2].toInt() and 255)
private fun ByteArray.int32(at: Int): Int = (uint16(at) shl 16) or uint16(at + 2)
