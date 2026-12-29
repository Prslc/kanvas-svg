package io.github.yukonga.kanvassvg

/** Supplies encoded OpenType or TrueType fonts for SVG font family names. */
public fun interface SvgFontResolver {
    /**
     * Returns the face for [family], CSS [weight] from 1 to 1000, and [italic], or null if unavailable.
     * The decoded family name preserves its case from the SVG. Match family names without regard to case.
     * `requiredFonts` checks the regular face at weight 400. Bound any reads performed by the resolver.
     */
    public fun resolve(family: String, weight: Int, italic: Boolean): ByteArray?
}

private const val SVG_MAX_FONT_LOOKUPS = 256

internal val svgGenericFontFamilies = setOf("serif", "sans-serif", "monospace", "cursive", "fantasy", "system-ui")

// A composite face can contain several independent sources. Do not fetch a
// range until a character (or the space used for metrics) actually needs it.
internal class SvgFontResource(val coverage: List<IntRange>, load: () -> SvgResolvedFont?) {
    private val loaded = lazy(load)
    val face: SvgResolvedFont? get() = loaded.value

    fun covers(point: Int, work: SvgFontWork): Boolean = coverage.isEmpty() || work.covers(coverage, point)

    fun close() {
        if (loaded.isInitialized()) face?.releaseSvgFont()
    }
}

internal class SvgFontResources(
    private val fallback: SvgFontResources?,
    private val load: (String, Int, Boolean) -> List<SvgFontResource>?,
) {
    constructor(resolver: SvgFontResolver, maxBytes: Int) : this(null, boundedFontLoader(resolver, maxBytes))

    private data class Key(val family: String, val weight: Int, val italic: Boolean)

    private val faces = HashMap<Key, List<SvgFontResource>?>()

    fun hasFamily(family: String): Boolean = resolve(family, 400, false)?.any { it.face != null } == true || svgHasFontFamily(family)

    fun resolve(family: SvgFontFamily, weight: Int, italic: Boolean): List<SvgFontResource>? =
        resolve(family.name, weight, italic, allowGeneric = family.quoted)

    private fun resolve(family: String, weight: Int, italic: Boolean, allowGeneric: Boolean = true): List<SvgFontResource>? {
        if (family.isEmpty()) return null
        val name = family.lowercase()
        if (!allowGeneric && name in svgGenericFontFamilies) return null
        val key = Key(name, weight, italic)
        if (key !in faces && faces.size < SVG_MAX_FONT_LOOKUPS) faces[key] = load(family, weight, italic)
        return faces[key] ?: fallback?.resolve(family, weight, italic, allowGeneric)
    }

    fun close() {
        for (family in faces.values) family?.forEach(SvgFontResource::close)
        faces.clear()
    }
}

private fun boundedFontLoader(resolver: SvgFontResolver, maxBytes: Int): (String, Int, Boolean) -> List<SvgFontResource>? {
    var remaining = maxBytes.coerceAtLeast(0)
    return load@{ family, weight, italic ->
        if (remaining <= 0) return@load null
        val bytes = resolver.resolve(family, weight, italic) ?: return@load null
        if (bytes.size !in 1..remaining) return@load null
        remaining -= bytes.size
        val resource = SvgFontResource(emptyList()) { svgLoadFont(bytes, weight, italic) }
        if (resource.face == null) null else listOf(resource)
    }
}

internal expect class SvgResolvedFont

internal expect fun svgLoadFont(bytes: ByteArray, weight: Int, italic: Boolean): SvgResolvedFont?
internal expect fun SvgResolvedFont.releaseSvgFont()
