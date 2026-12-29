package io.github.yukonga.kanvassvg

import io.github.yukonga.kanvassvg.graphics.Path
import io.github.yukonga.kanvassvg.graphics.svgXmlBytes
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

private const val SVG_NAMESPACE = "http://www.w3.org/2000/svg"
private const val XHTML_NAMESPACE = "http://www.w3.org/1999/xhtml"
private const val XLINK_NAMESPACE = "http://www.w3.org/1999/xlink"
private const val XML_NAMESPACE = "http://www.w3.org/XML/1998/namespace"
internal const val SVG_MAX_REFERENCE_DEPTH = 48
internal const val SVG_MAX_WORK = 16_384

private val readmeElements = setOf(
    "svg", "g", "defs", "title", "desc", "path", "rect", "circle", "ellipse", "line", "polyline", "polygon",
    "text", "tspan", "linearGradient", "radialGradient", "stop", "clipPath", "mask", "metadata", "symbol", "use", "pattern",
    "filter", "feGaussianBlur", "feOffset", "feMerge", "feMergeNode", "feColorMatrix", "feBlend", "feFlood",
    "feComposite", "feDropShadow",
) + smilAnimationElements
private val defaultElements = readmeElements + svgFontDefinitionElements + setOf(
    "altGlyph",
    "a", "switch", "style", "image", "foreignObject", "marker", "textPath", "tref", "textArea", "tbreak", "view", "solidColor", "feComponentTransfer",
    "feFuncR", "feFuncG", "feFuncB", "feFuncA", "feConvolveMatrix", "feDiffuseLighting", "feSpecularLighting",
    "feDistantLight", "fePointLight", "feSpotLight", "feDisplacementMap", "feImage", "feMorphology", "feTile", "feTurbulence",
    "color-profile",
)
private val gradientElements = setOf("linearGradient", "radialGradient")
private val readmeHrefElements = gradientElements + setOf("use", "pattern") + smilAnimationElements
private val readmePaint = setOf("fill", "stroke", "clip-path", "mask", "filter", "pattern")
private val conditionalSeparator = Regex("[ \\t\\r\\n]+")
private const val SVG11_FEATURE = "http://www.w3.org/TR/SVG11/feature#"
private val svg11Features = setOf(
    "CoreAttribute", "Structure", "BasicStructure", "ContainerAttribute", "ConditionalProcessing", "Image", "Style",
    "ViewportAttribute", "Shape", "Text", "BasicText", "PaintAttribute", "BasicPaintAttribute", "OpacityAttribute",
    "GraphicsAttribute", "BasicGraphicsAttribute", "Marker", "ColorProfile", "Gradient", "Pattern", "Clip",
    "BasicClip", "Mask", "Filter", "BasicFilter", "Font", "BasicFont", "Hyperlinking", "Extensibility", "View",
    "XlinkAttribute", "SVG-static", "Animation", "SVG-animation",
).mapTo(HashSet()) { SVG11_FEATURE + it }
private const val SVG_TINY_FEATURE = "http://www.w3.org/Graphics/SVG/feature/1.2/#"
private val svgTinyFeatures = setOf(
    "CoreAttribute", "Structure", "ConditionalProcessing", "ConditionalProcessingAttribute", "Image", "Shape",
    "Text", "PaintAttribute", "OpacityAttribute", "GraphicsAttribute", "Gradient", "SolidColor", "Hyperlinking",
    "XlinkAttribute", "ViewportAttribute", "TextFlow", "Font", "Animation",
).mapTo(HashSet()) { SVG_TINY_FEATURE + it }

internal val svgRasterMimeTypes = setOf("image/png", "image/jpeg", "image/gif", "image/webp", "image/avif")
internal const val SVG_MIME_TYPE = "image/svg+xml"
private const val SVG_ID = "[^\\p{C}\\p{Z}\"'<>\\\\()]+"
private val localHref = Regex("#($SVG_ID)")
private val localPaint = Regex(
    "url\\(\\s*(?:(['\"])\\s*#([^\"'<>\\\\()\\p{C}]+?)\\s*\\1|#($SVG_ID))\\s*\\)(?:\\s*([a-z]+|#[0-9a-f]+|(?:rgba?|hsla?)\\([0-9.,%+\\s-]+\\)))?",
    RegexOption.IGNORE_CASE,
)

internal class SvgXmlBase(val value: String, val parent: SvgXmlBase?)

internal class SvgXmlAttribute(val name: String, val namespace: String, val value: String)

internal class SvgNode(
    val name: String,
    val attributes: Map<String, String>,
    val children: List<SvgNode>,
    val text: String = "",
    val inTextSubtree: Boolean = false,
    val xmlBase: SvgXmlBase? = null,
    val isXhtml: Boolean = false,
    val namespace: String = if (isXhtml) XHTML_NAMESPACE else "",
    val originalAttributes: List<SvgXmlAttribute>? = null,
    val hasConditions: Boolean = "requiredExtensions" in attributes || "requiredFeatures" in attributes ||
        "requiredFormats" in attributes || "requiredFonts" in attributes || "systemLanguage" in attributes,
) {
    // Lazily cached immutable parsed declarations for this node's static attributes / inline style.
    @Volatile
    internal var cachedInlineDeclarations: SvgInlineDeclarations? = null

    @Volatile
    internal var cachedPresentation: SvgCachedPresentation? = null

    operator fun get(name: String): String? = attributes[name]

    fun passesRenderingConditions(resources: SvgFontResources? = null, documentHasFont: ((String) -> Boolean)? = null): Boolean {
        if (!hasConditions) return true
        this["requiredExtensions"]?.let { extensions ->
            if (extensions.split(conditionalSeparator).any { it != XHTML_NAMESPACE }) return false
        }
        val features = this["requiredFeatures"]
        if (features != null && !features.split(conditionalSeparator).all { it in svg11Features || it in svgTinyFeatures }) return false
        val formats = this["requiredFormats"]
        if (formats != null && !formats.split(conditionalSeparator).all { type ->
            val mime = type.lowercase()
            mime == SVG_MIME_TYPE || mime in svgRasterMimeTypes
        }) return false
        this["requiredFonts"]?.let { value ->
            val fonts = svgFontFamilies(value) ?: return false
            if (!fonts.all {
                    (it.quoted || it.name.lowercase() !in svgGenericFontFamilies) &&
                        (documentHasFont?.invoke(it.name) == true || (resources?.hasFamily(it.name) ?: svgHasFontFamily(it.name)))
                }) return false
        }
        val languages = this["systemLanguage"] ?: return true
        val language = svgSystemLanguageTag()
        return languages.split(',').any { entry ->
            val tag = entry.trim()
            tag.isNotEmpty() && (language.equals(tag, true) || language.startsWith("$tag-", true))
        }
    }
}

internal data class SvgViewport(
    val width: Float, val height: Float, val left: Float = 0f, val top: Float = 0f,
    val cssWidth: Float = width, val cssHeight: Float = height,
    val rootFontSize: Float = 16f,
    val dpi: Float = 96f,
) {
    val diagonal: Float get() = kotlin.math.hypot(width, height) * 0.70710677f

    fun userCoordinates(width: Float, height: Float, left: Float = 0f, top: Float = 0f): SvgViewport =
        if (width == this.width && height == this.height && left == this.left && top == this.top) this
        else SvgViewport(width, height, left, top, cssWidth, cssHeight, rootFontSize, dpi)
}

/** Selects the SVG features accepted by the parser. */
public enum class SvgInput {
    /** Full SVG/SVGZ support including stylesheets, declarative animations, embedded images, and caller-supplied resources. */
    Default,

    /** Restricted subset used for sanitized README and registry assets. */
    Readme,
}

internal class DetachedSvgSubtree(val parent: SvgNode, val node: SvgNode)

private const val PATH_BUCKET_COUNT = 128
private const val MAX_PATH_BUCKET_DEPTH = 8
private const val MAX_COMPILED_STYLESHEET_CACHE_ENTRIES = 4

@OptIn(ExperimentalAtomicApi::class)
internal class SvgStaticPathCache {
    // Probe by the actual components. A hit needs neither a temporary key nor a new geometry.
    private class Entry(
        val kind: Byte, val data: String, val fillType: Path.FillType, val shape: SvgCachedStaticShape, val next: Entry?,
    ) {
        fun matches(kind: Byte, data: String, fillType: Path.FillType) =
            this.kind == kind && this.fillType == fillType && this.data == data
    }
    private val entries = AtomicReference<AtomicArray<Entry?>?>(null)

    private fun bucket(kind: Byte, data: String, fillType: Path.FillType): Int {
        val hash = (kind * 31 + data.hashCode()) * 31 + fillType.ordinal
        return (hash xor (hash ushr 16)) and (PATH_BUCKET_COUNT - 1)
    }

    fun get(kind: Byte, data: String, fillType: Path.FillType): SvgCachedStaticShape? {
        val table = entries.load() ?: return null
        val index = bucket(kind, data, fillType)
        // Chains only grow. A second bucket can contain this key only if the first filled up.
        repeat(2) { offset ->
            var entry = table.loadAt((index + offset) and (PATH_BUCKET_COUNT - 1))
            var depth = 0
            while (entry != null) {
                if (entry.matches(kind, data, fillType)) return entry.shape
                depth++
                entry = entry.next
            }
            if (depth < MAX_PATH_BUCKET_DEPTH) return null
        }
        return null
    }

    fun put(kind: Byte, data: String, fillType: Path.FillType, shape: SvgCachedStaticShape) {
        val table = entries.load() ?: AtomicArray(arrayOfNulls<Entry>(PATH_BUCKET_COUNT)).let {
            entries.compareAndExchange(null, it) ?: it
        }
        val index = bucket(kind, data, fillType)
        repeat(2) { offset ->
            val slot = (index + offset) and (PATH_BUCKET_COUNT - 1)
            while (true) {
                val head = table.loadAt(slot)
                var current = head
                var depth = 0
                while (current != null) {
                    if (current.matches(kind, data, fillType)) return
                    depth++
                    current = current.next
                }
                if (depth == MAX_PATH_BUCKET_DEPTH) break
                if (table.compareAndSetAt(slot, head, Entry(kind, data, fillType, shape, head))) return
            }
        }
    }

    fun clear() {
        entries.store(null)
    }
}

internal data class SvgStyleSheetCacheKey(
    val darkMode: Boolean,
    val hasViewport: Boolean,
    val viewportWidthBits: Int,
    val viewportHeightBits: Int,
    val viewportDpiBits: Int,
    val viewportRootFontSizeBits: Int,
)

@OptIn(ExperimentalAtomicApi::class)
internal class SvgDocument(
    val root: SvgNode,
    val ids: Map<String, SvgNode>,
    val styleSheetLinks: List<SvgStyleSheetLink> = emptyList(),
    private val referenceText: String = "",
    private val textIds: Map<String, TextSpan> = emptyMap(),
    val detachedSubtrees: List<DetachedSvgSubtree> = emptyList(),
    val input: SvgInput = SvgInput.Default,
    animations: List<SmilSource>,
) {
    internal val nodeIndex: SvgNodeIndex by lazy { buildSvgNodeIndex(root, detachedSubtrees) }
    // Complete bounded compilation inside the parser's result boundary, before metrics or controllers can read it.
    val smilPlan = compileSmilDocumentPlan(this, animations)
    val animationTargets: Set<SvgNode> by lazy { smilPlan.specs.mapTo(HashSet()) { it.target } }
    internal val staticPathCache = SvgStaticPathCache()
    private val compiledStyleSheets = AtomicReference<List<Pair<SvgStyleSheetCacheKey, SvgCompiledStyleSheet>>>(emptyList())

    internal fun getCompiledStyleSheet(darkMode: Boolean, viewport: SvgViewport?): SvgCompiledStyleSheet? {
        val list = compiledStyleSheets.load()
        if (list.isEmpty()) return null
        val hasVp = viewport != null
        val wBits = viewport?.cssWidth?.toBits() ?: 0
        val hBits = viewport?.cssHeight?.toBits() ?: 0
        val dpiBits = viewport?.dpi?.toBits() ?: 0
        val rootFontBits = viewport?.rootFontSize?.toBits() ?: 0
        for ((key, sheet) in list) {
            if (key.darkMode != darkMode) continue
            if (!sheet.hasViewportMediaQueries) return sheet
            if (key.hasViewport == hasVp && key.viewportWidthBits == wBits && key.viewportHeightBits == hBits &&
                key.viewportDpiBits == dpiBits && key.viewportRootFontSizeBits == rootFontBits
            ) {
                return sheet
            }
        }
        return null
    }

    internal fun putCompiledStyleSheet(darkMode: Boolean, viewport: SvgViewport?, sheet: SvgCompiledStyleSheet) {
        val key = if (sheet.hasViewportMediaQueries) {
            SvgStyleSheetCacheKey(
                darkMode = darkMode,
                hasViewport = viewport != null,
                viewportWidthBits = viewport?.cssWidth?.toBits() ?: 0,
                viewportHeightBits = viewport?.cssHeight?.toBits() ?: 0,
                viewportDpiBits = viewport?.dpi?.toBits() ?: 0,
                viewportRootFontSizeBits = viewport?.rootFontSize?.toBits() ?: 0,
            )
        } else {
            SvgStyleSheetCacheKey(
                darkMode = darkMode,
                hasViewport = false,
                viewportWidthBits = 0,
                viewportHeightBits = 0,
                viewportDpiBits = 0,
                viewportRootFontSizeBits = 0,
            )
        }
        while (true) {
            val current = compiledStyleSheets.load()
            val next = ArrayList<Pair<SvgStyleSheetCacheKey, SvgCompiledStyleSheet>>(MAX_COMPILED_STYLESHEET_CACHE_ENTRIES)
            next.add(key to sheet)
            for (existing in current) {
                if (existing.first != key && next.size < MAX_COMPILED_STYLESHEET_CACHE_ENTRIES) {
                    next.add(existing)
                }
            }
            if (compiledStyleSheets.compareAndSet(current, next)) return
        }
    }

    internal fun clearCaches() {
        staticPathCache.clear()
        compiledStyleSheets.store(emptyList())
    }

    class TextSpan(val start: Int) {
        var end = start
    }

    fun textById(id: String): String? {
        val span = textIds[id] ?: return null
        require(span.end - span.start <= 65_536) { "SVG referenced text exceeds limits" }
        return referenceText.substring(span.start, span.end)
    }
}

internal class SvgLimitException(val reason: SvgFailureReason, message: String) : IllegalArgumentException(message)

internal fun parseSvgInputResult(bytes: ByteArray, options: SvgParseOptions): SvgResult<SvgDocument> = try {
    if (bytes.size > options.maxBytes) {
        throw SvgLimitException(
            SvgFailureReason.InputLimitExceeded,
            "SVG input (${bytes.size} bytes) exceeds maxBytes (${options.maxBytes})",
        )
    }
    val xml = if (options.input == SvgInput.Default) {
        try {
            svgXmlBytes(bytes, options.maxBytes)
        } catch (error: IllegalArgumentException) {
            val message = error.message
            if (message != null && (message.contains("limit", ignoreCase = true) ||
                message.contains("exceeds the expected size", ignoreCase = true))
            ) {
                throw SvgLimitException(SvgFailureReason.InputLimitExceeded, message)
            }
            throw error
        }
    } else bytes
    SvgResult.Success(parseSvg(xml, options.input, options.maxBytes, options.maxElements, options.maxDepth))
} catch (error: SvgLimitException) {
    SvgResult.Failure(error.reason, error.message)
} catch (error: IllegalArgumentException) {
    val message = error.message
    val reason = when {
        message == null -> SvgFailureReason.InvalidInput
        message.contains("byte limit", ignoreCase = true) ||
            message.contains("Expanded SVG XML exceeds", ignoreCase = true) -> SvgFailureReason.InputLimitExceeded
        message.contains("entity nesting exceeds", ignoreCase = true) ||
            message.contains("entities exceed", ignoreCase = true) -> SvgFailureReason.ComplexityLimitExceeded
        else -> SvgFailureReason.InvalidInput
    }
    SvgResult.Failure(reason, message)
}

internal fun parseSvgInput(bytes: ByteArray, maxBytes: Int, input: SvgInput): SvgDocument? =
    if (maxBytes <= 0) null
    else parseSvgInputResult(bytes, SvgParseOptions { this.input = input; this.maxBytes = maxBytes }).getOrNull()

internal fun parseSvg(
    bytes: ByteArray,
    input: SvgInput,
    maxBytes: Int = bytes.size,
    maxElements: Int = SvgParseOptions.DEFAULT_MAX_ELEMENTS,
    maxDepth: Int = SvgParseOptions.DEFAULT_MAX_DEPTH,
    chargeExpandedBytes: ((Int) -> Unit)? = null,
): SvgDocument = readSvgXml(bytes, input, maxBytes, chargeExpandedBytes) { parser, declaredIdAttributes ->
    parseSvg(parser, input, declaredIdAttributes, maxElements, maxDepth)
}

private fun parseSvg(
    parser: SvgXmlReader,
    input: SvgInput,
    declaredIdAttributes: Map<String, String>,
    maxElements: Int,
    maxDepth: Int,
): SvgDocument {
    val readme = input == SvgInput.Readme
    val allowed = if (readme) readmeElements else defaultElements
    val ids = LinkedHashMap<String, SvgNode>()
    val references = ArrayList<Triple<SvgNode, String, String>>()
    var animations: ArrayList<SmilSource>? = null
    var count = 0
    val textIds = if (readme) null else HashMap<String, SvgDocument.TextSpan>()
    var referenceText: StringBuilder? = null
    var activeTextSpans = 0
    val emptyText = SvgDocument.TextSpan(0)

    fun svgNamespace(): Boolean = parser.namespace.isEmpty() || parser.namespace == SVG_NAMESPACE

    fun qualifiedName(prefix: String, localName: String): String =
        if (prefix.isEmpty()) localName else "$prefix:$localName"

    fun xmlTextId(allowSvgId: Boolean = false): String? {
        val declaredAttribute = if (declaredIdAttributes.isEmpty()) null
            else declaredIdAttributes[qualifiedName(parser.prefix, parser.name)]
        for (index in 0 until parser.attributeCount) {
            val name = parser.attributeName(index)
            val namespace = parser.attributeNamespace(index)
            if (name == "id" && (namespace == XML_NAMESPACE || allowSvgId && namespace.isEmpty()) ||
                declaredAttribute != null && declaredAttribute == qualifiedName(parser.attributePrefix(index), name)
            ) {
                val value = parser.attributeValue(index).trim()
                if (value.length in 1..65_536) return value
            }
        }
        return null
    }

    // Keep text ranges in XML document order, including IDs outside the rendering tree.
    fun beginTextSpan(id: String?): SvgDocument.TextSpan? {
        if (textIds == null || id.isNullOrEmpty() || id in textIds) return null
        return SvgDocument.TextSpan(referenceText?.length ?: 0).also {
            textIds[id] = it
            activeTextSpans++
        }
    }

    fun appendReferenceText(content: String) {
        if (activeTextSpans == 0 || content.isEmpty()) return
        (referenceText ?: StringBuilder().also { referenceText = it }).append(content)
    }

    fun endTextSpan(span: SvgDocument.TextSpan?) {
        if (span == null) return
        span.end = referenceText?.length ?: 0
        activeTextSpans--
    }

    fun currentElementXmlBase(parentBase: SvgXmlBase?): SvgXmlBase? {
        if (readme) return null
        for (index in 0 until parser.attributeCount) {
            if (parser.attributeName(index) == "base" && parser.attributeNamespace(index) == XML_NAMESPACE) {
                val base = parser.attributeValue(index).trim()
                if (base.isNotEmpty()) return SvgXmlBase(base, parentBase)
            }
        }
        return parentBase
    }

    var detachedSubtrees: MutableList<DetachedSvgSubtree>? = null
    lateinit var parseKnownElement: (Boolean, SvgXmlBase?) -> SvgNode

    fun skipElement(
        inTextSubtree: Boolean = false,
        parentBase: SvgXmlBase? = null,
        enclosingNode: SvgNode? = null,
        allowKnownSvgDescendants: Boolean = false,
    ): SvgNode? {
        if (++count > maxElements || parser.depth > maxDepth) {
            throw SvgLimitException(SvgFailureReason.ComplexityLimitExceeded, "SVG element count or depth exceeds limits")
        }
        val unknownName = parser.name
        val unknownNamespace = parser.namespace
        val xmlBase = currentElementXmlBase(parentBase)
        val span = beginTextSpan(xmlTextId(allowSvgId = unknownNamespace == SVG_NAMESPACE))
        var detachedChildren: ArrayList<SvgNode>? = null
        while (true) {
            when (parser.next()) {
                SvgXmlToken.Start -> {
                    if (allowKnownSvgDescendants && svgNamespace() && parser.name in allowed) {
                        val parsed = parseKnownElement(inTextSubtree, xmlBase)
                        (detachedChildren ?: ArrayList<SvgNode>().also { detachedChildren = it }).add(parsed)
                    } else {
                        val childAllowKnown = allowKnownSvgDescendants && svgNamespace() && parser.name !in inertUnknownSvgElements
                        val nestedUnknown = skipElement(inTextSubtree, xmlBase, enclosingNode = null, allowKnownSvgDescendants = childAllowKnown)
                        if (nestedUnknown != null) {
                            (detachedChildren ?: ArrayList<SvgNode>().also { detachedChildren = it }).add(nestedUnknown)
                        }
                    }
                }
                SvgXmlToken.End -> break
                SvgXmlToken.Text -> if (activeTextSpans != 0) appendReferenceText(requireNotNull(parser.text))
                SvgXmlToken.Done, SvgXmlToken.Doctype -> throw IllegalArgumentException("Invalid SVG XML")
                SvgXmlToken.Instruction, SvgXmlToken.Other -> Unit
            }
        }
        endTextSpan(span)
        val collected = detachedChildren ?: return null
        val unknownNode = SvgNode(
            name = unknownName,
            attributes = emptyMap(),
            children = collected,
            inTextSubtree = inTextSubtree,
            xmlBase = xmlBase,
            namespace = unknownNamespace,
        )
        if (enclosingNode != null) {
            (detachedSubtrees ?: ArrayList<DetachedSvgSubtree>().also { detachedSubtrees = it })
                .add(DetachedSvgSubtree(enclosingNode, unknownNode))
        }
        return unknownNode
    }

    fun element(
        inTextSubtree: Boolean = false, parentBase: SvgXmlBase? = null, xhtml: Boolean = false,
        parent: SvgNode? = null, collectAnimations: Boolean = true,
    ): SvgNode {
        val attributeCount = parser.attributeCount
        if (++count > maxElements || parser.depth > maxDepth || attributeCount > 64) {
            throw SvgLimitException(SvgFailureReason.ComplexityLimitExceeded, "SVG element count, depth, or attribute count exceeds limits")
        }
        val name = parser.name
        val elementNamespace = parser.namespace
        require(xhtml || name in allowed && (elementNamespace.isEmpty() || elementNamespace == SVG_NAMESPACE))
        val foreignContent = xhtml || name == "foreignObject"
        val attributes = LinkedHashMap<String, String>(attributeCount + (attributeCount + 2) / 3)
        var hasConditions = false
        var refs: ArrayList<Pair<String, String>>? = null
        fun reference(property: String, id: String) {
            (refs ?: ArrayList<Pair<String, String>>().also { refs = it }).add(property to id)
        }
        var readmeHref: String? = null
        var svgId: String? = null
        var xmlId: String? = null
        var preserveOriginalAttributes = false
        for (index in 0 until attributeCount) {
            val attr = parser.attributeName(index)
            val namespace = parser.attributeNamespace(index)
            val rawValue = parser.attributeValue(index)
            val value = if (name == "glyph" && attr == "unicode" ||
                (name == "hkern" || name == "vkern") && (attr == "u1" || attr == "u2")
            ) rawValue else rawValue.trim()
            val embeddedImage = if (xhtml) name == "img" && attr == "src"
                else (name == "image" || name == "feImage") && attr == "href"
            val embedded = !readme && (embeddedImage && value.startsWith("data:image/", ignoreCase = true) ||
                name == "color-profile" && attr == "href" && value.startsWith("data:", ignoreCase = true))
            require(embedded || value.length <= 65_536)
            if (attr.startsWith("on", ignoreCase = true)) {
                require(!readme)
                continue
            }
            if (!readme && (namespace.isNotEmpty() || rawValue != value)) preserveOriginalAttributes = true
            val key = when (namespace) {
                "" -> attr
                XML_NAMESPACE -> "xml:$attr"
                XLINK_NAMESPACE -> if (attr == "href" && !xhtml) attr else continue
                else -> continue
            }
            require(!readme || attr != "style")
            when {
                key == "href" -> {
                    val id = if (readme) {
                        require(name in readmeHrefElements)
                        requireNotNull(svgHref(value))
                    } else null
                    if (namespace == XLINK_NAMESPACE && "href" in attributes) continue
                    readmeHref = id
                }
                readme && value.contains("url(", ignoreCase = true) -> {
                    if (name in smilAnimationElements && key in setOf("from", "to", "by", "values")) {
                        // Validated comprehensively below in validateReadmeSmilElement.
                    } else {
                        require(key in readmePaint)
                        val paint = requireNotNull(localPaint.matchEntire(value))
                        require(paint.groups[4] == null || key == "fill" || key == "stroke")
                        reference(key, paint.localPaintId())
                    }
                }
            }
            attributes[key] = value
            when (key) {
                "id" -> if (!xhtml) svgId = value
                "xml:id" -> xmlId = value
                "requiredExtensions", "requiredFeatures", "requiredFormats", "requiredFonts", "systemLanguage" -> hasConditions = true
            }
        }
        if (readme && name in smilAnimationElements) {
            validateReadmeSmilElement(name, attributes) { refAttr, refId ->
                if (refAttr != "href") reference(refAttr, refId)
            }
        }
        readmeHref?.let { reference("href", it) }
        val xmlBase = if (readme) null else attributes["xml:base"]?.takeIf(String::isNotEmpty)
            ?.let { SvgXmlBase(it, parentBase) } ?: parentBase
        // Selectors use expanded XML names and original values, before SVG aliases and trimming.
        val originalAttributes = if (preserveOriginalAttributes) List(attributeCount) { index ->
            SvgXmlAttribute(parser.attributeName(index), parser.attributeNamespace(index), parser.attributeValue(index))
        } else null
        val elementId = svgId ?: xmlId
        val textId = elementId ?: if (!readme && declaredIdAttributes.isNotEmpty()) xmlTextId() else null
        var token = parser.next()
        val children = if (token == SvgXmlToken.End) null else ArrayList<SvgNode>()
        val node = SvgNode(
            name, attributes, children.orEmpty(), inTextSubtree = inTextSubtree, xmlBase = xmlBase, isXhtml = xhtml,
            namespace = elementNamespace, originalAttributes = originalAttributes, hasConditions = hasConditions,
        )
        // Match SVG fragment lookup in document order, even when an export repeats an ID.
        if (!xhtml && elementId != null && elementId !in ids) ids[elementId] = node
        // Collect in tree order, stopping at animation elements. Resolve href only after
        // the entire ID table is known; detached subtrees are not timing roots.
        val animation = collectAnimations && !xhtml && name in smilActiveAnimationElements
        if (animation && parent != null) {
            (animations ?: ArrayList<SmilSource>().also { animations = it }).add(SmilSource(node, parent))
        }
        if (children == null) {
            if (textIds != null && !textId.isNullOrEmpty() && textId !in textIds) textIds[textId] = emptyText
            refs?.forEach { (attribute, id) -> references.add(Triple(node, attribute, id)) }
            return node
        }
        val textSpan = beginTextSpan(textId)
        var text: StringBuilder? = null
        fun flushText() {
            val pending = text ?: return
            if (pending.isEmpty()) return
            children.add(SvgNode("#text", emptyMap(), emptyList(), pending.toString()))
            pending.clear()
        }
        while (true) {
            when (token) {
                SvgXmlToken.Start -> {
                    val styleLink = !readme && parser.namespace == XHTML_NAMESPACE && parser.name == "link"
                    val childIsXhtml = styleLink || foreignContent && parser.namespace == XHTML_NAMESPACE
                    val supported = when {
                        styleLink -> true
                        childIsXhtml -> parser.name !in skippedXhtmlElements
                        foreignContent -> parser.namespace == SVG_NAMESPACE && (parser.name == "svg" || parser.name == "style")
                        else -> svgNamespace() && parser.name in allowed
                    }
                    val childInText = !foreignContent && (inTextSubtree || name == "text" || name == "textArea")
                    if (readme || supported) {
                        flushText()
                        children.add(element(childInText, xmlBase, childIsXhtml, node, collectAnimations && !animation))
                    } else {
                        val indexUnknownSvg = !readme && !foreignContent && svgNamespace() && parser.name !in inertUnknownSvgElements
                        val _ = skipElement(childInText, xmlBase, enclosingNode = node, allowKnownSvgDescendants = indexUnknownSvg)
                    }
                }
                SvgXmlToken.End -> break
                SvgXmlToken.Text -> {
                    val content = requireNotNull(parser.text)
                    appendReferenceText(content)
                    if (foreignContent || name in textContainers) {
                        val pending = text ?: StringBuilder().also { text = it }
                        require(pending.length + content.length <= 65_536)
                        pending.append(content)
                    }
                }
                SvgXmlToken.Doctype, SvgXmlToken.Done -> throw IllegalArgumentException("Invalid SVG XML")
                SvgXmlToken.Instruction -> require(!readme)
                SvgXmlToken.Other -> Unit
            }
            token = parser.next()
        }
        endTextSpan(textSpan)
        flushText()
        refs?.forEach { (attribute, id) -> references.add(Triple(node, attribute, id)) }
        return node
    }
    parseKnownElement = { inText, base -> element(inText, base, collectAnimations = false) }

    var root: SvgNode? = null
    var styleSheetLinks: MutableList<SvgStyleSheetLink>? = null
    while (true) {
        when (parser.next()) {
            SvgXmlToken.Start -> {
                require(root == null && parser.name == "svg")
                root = element()
            }
            SvgXmlToken.Done -> break
            SvgXmlToken.Doctype -> require(!readme && root == null && !hasUnquotedBracket(parser.text))
            SvgXmlToken.Instruction -> {
                require(!readme)
                if (root == null && (styleSheetLinks?.size ?: 0) < MAX_SVG_STYLESHEET_LINKS) {
                    parseSvgStyleSheetInstruction(parser.text.orEmpty())?.let { link ->
                        (styleSheetLinks ?: ArrayList<SvgStyleSheetLink>().also { styleSheetLinks = it }).add(link)
                    }
                }
            }
            SvgXmlToken.End, SvgXmlToken.Text, SvgXmlToken.Other -> Unit
        }
    }
    return SvgDocument(
        requireNotNull(root),
        ids,
        styleSheetLinks.orEmpty(),
        referenceText?.toString().orEmpty(),
        textIds.orEmpty(),
        detachedSubtrees.orEmpty(),
        input,
        animations.orEmpty(),
    ).also {
        if (readme) validateReadmeReferences(it, references)
    }
}

private fun hasUnquotedBracket(text: String?): Boolean {
    if (text == null) return false
    var quote: Char? = null
    for (char in text) {
        when {
            char == quote -> quote = null
            quote != null -> Unit
            char == '\'' || char == '"' -> quote = char
            char == '[' -> return true
        }
    }
    return false
}

private val textContainers = setOf("text", "textArea", "tspan", "textPath", "tref", "altGlyph", "a", "style", "title", "desc")
private val skippedXhtmlElements = setOf("script", "iframe", "object", "embed", "template", "head")
private val inertUnknownSvgElements = setOf("script", "audio", "video", "canvas", "iframe", "object", "embed")

private fun validateReadmeReferences(document: SvgDocument, references: List<Triple<SvgNode, String, String>>) {
    val parentOf = HashMap<SvgNode, SvgNode>()
    fun indexParents(node: SvgNode) {
        for (child in node.children) {
            if (child.name != "#text") {
                parentOf[child] = node
                indexParents(child)
            }
        }
    }
    indexParents(document.root)
    val targets = HashMap<SvgNode, MutableList<SvgNode>>()
    for ((source, attribute, id) in references) {
        val target = document.ids[id] ?: continue
        val valid = when (attribute) {
            "clip-path" -> target.name == "clipPath"
            "mask" -> target.name == "mask"
            "href" -> when (source.name) {
                "use" -> true
                "pattern" -> target.name == "pattern"
                "mpath" -> target.name in setOf("path", "rect", "circle", "ellipse", "line", "polyline", "polygon")
                in smilActiveAnimationElements -> target.name !in smilAnimationElements && !target.isXhtml
                else -> target.name in gradientElements
            }
            else -> true
        }
        require(valid)
        if (source.name in smilAnimationElements) {
            if (attribute == "href") {
                // Target type is validated above; do not add an animation->target edge that would
                // falsely flag `<rect id="r"><animate href="#r"/></rect>` as a DOM cycle.
                continue
            }
            // Attach animated paint/effect url(#id) references to the animation's host target node so
            // cycles like `<pattern id="p"><use href="#r"/></pattern><rect id="r"/><set href="#r" attributeName="fill" to="url(#p)"/>` are caught.
            val animHost = source["href"]?.let(::svgHref)?.let(document.ids::get) ?: parentOf[source] ?: continue
            targets.getOrPut(animHost, ::ArrayList).add(target)
        } else {
            targets.getOrPut(source, ::ArrayList).add(target)
        }
    }
    val measured = HashMap<SvgNode, Pair<Int, Int>>()
    fun measure(node: SvgNode, remainingDepth: Int): Pair<Int, Int> {
        require(remainingDepth > 0)
        measured[node]?.let {
            require(it.first in 1..remainingDepth)
            return it
        }
        measured[node] = 0 to 0
        var depth = 1
        var count = 1
        fun add(child: SvgNode) {
            if (child.name == "#text") return
            val (childDepth, childCount) = measure(child, remainingDepth - 1)
            count += childCount
            require(count <= SVG_MAX_WORK)
            depth = maxOf(depth, childDepth + 1)
        }
        node.children.forEach(::add)
        targets[node]?.forEach(::add)
        return (depth to count).also { measured[node] = it }
    }
    measure(document.root, SVG_MAX_REFERENCE_DEPTH)
}

internal class SvgPaintUrl(val href: String, val fallback: String)

internal fun svgUrlHref(value: String?): String? = svgPaintUrl(value)?.takeIf { it.fallback.isEmpty() }?.href

internal fun svgPaintUrl(value: String?): SvgPaintUrl? {
    if (value == null || !value.startsWith("url(", ignoreCase = true)) return null
    val cursor = CssCursor(value.substring(4))
    cursor.skipSpace()
    val href = when (val quote = cursor.peek()) {
        '\'', '"' -> {
            cursor.take()
            cursor.string(quote)?.trim() ?: return null
        }
        else -> cursor.until(")").trimEnd().takeUnless { url ->
            url.any { it.isWhitespace() || it == '\'' || it == '"' || it == '(' }
        } ?: return null
    }
    cursor.skipSpace()
    if (cursor.take() != ')' || href.isEmpty()) return null
    return SvgPaintUrl(href, value.substring(4 + cursor.position).trim())
}

internal fun svgHref(value: String?): String? = value?.trim()?.let {
    localHref.matchEntire(it)?.groupValues?.get(1)?.let(::decodeLocalId)
}

private fun MatchResult.localPaintId(): String = decodeLocalId(groupValues[2].ifEmpty { groupValues[3] })

private fun decodeLocalId(id: String): String {
    if ('%' !in id) return id
    val bytes = id.encodeToByteArray()
    var read = bytes.indexOf('%'.code.toByte())
    var write = read
    while (read < bytes.size) {
        val next = bytes[read++]
        if (next == '%'.code.toByte() && read + 1 < bytes.size) {
            val high = bytes[read].toInt().toChar().digitToIntOrNull(16)
            val low = bytes[read + 1].toInt().toChar().digitToIntOrNull(16)
            if (high != null && low != null) {
                bytes[write++] = ((high shl 4) or low).toByte()
                read += 2
                continue
            }
        }
        bytes[write++] = next
    }
    return bytes.decodeToString(endIndex = write)
}

