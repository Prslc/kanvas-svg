package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SvgFontResolverTest {
    @Test
    fun longInheritedFamilyListRendersTheFirstAndLastSpans() = svgRasterTest {
        val square = Base64.decode(squarePeriodFont)
        val families = "Squares" + ",a".repeat(30_000)
        val spans = "<tspan>.</tspan>".repeat(1_999) + """<tspan x="22" fill="red">.</tspan>"""
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="24">
                <text font-family="$families" font-size="16" x="2" y="20">$spans</text>
            </svg>
        """.trimIndent()))
        val pixels = doc.renderResult(SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { family, _, _ -> square.takeIf { family == "Squares" } }
        }).getOrThrow().bitmap.toPixelMap()
        assertEquals(Color.Black, pixels[10, 12])
        assertEquals(Color.Red, pixels[30, 12])
    }

    @Test
    fun inheritedMissingFamiliesBeforeThePrimaryAreNotRetriedForEachSpan() = svgRasterTest {
        val square = Base64.decode(squarePeriodFont)
        val missing = "Uninstalled" + "x".repeat(32_768)
        val spans = "<tspan>.</tspan>".repeat(47) + """<tspan x="22" fill="red">.</tspan>"""
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="24">
                <text font-family="Absent,$missing,Parts,Squares" font-size="16" x="2" y="20">$spans</text>
            </svg>
        """.trimIndent()))
        val pixels = doc.renderResult(SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { name, _, _ ->
                when (name) {
                    "Parts" -> partsFont
                    "Squares" -> square
                    else -> null
                }
            }
        }).getOrThrow().bitmap.toPixelMap()
        assertEquals(Color.Black, pixels[10, 12])
        assertEquals(Color.Red, pixels[30, 12])
    }

    @Test
    fun failedFontSearchIsBoundedAcrossScopesButNotAcrossRenders() = svgRasterTest {
        val square = Base64.decode(squarePeriodFont)
        val missing = "Uninstalled" + "x".repeat(32_768)
        val spans = "<tspan>.</tspan>".repeat(48)
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="24">
                <text font-family="Lead,$missing,Last" font-size="16" x="2" y="20">$spans</text>
            </svg>
        """.trimIndent()))
        fun render(lead: ByteArray) = doc.renderResult(SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { name, _, _ ->
                when (name) {
                    "Lead" -> lead
                    "Last" -> square
                    else -> null
                }
            }
        })
        // The initial face lacks the period. Each scope must search the family list,
        // including the long unsuccessful name, before it can select the final face.
        val failure = assertNotNull(render(partsFont).failureOrNull())
        assertEquals(SvgFailureReason.RenderLimitExceeded, failure.reason)
        val pixels = render(square).getOrThrow().bitmap.toPixelMap()
        assertEquals(Color.Black, pixels[10, 12])
        assertEquals(Color.Black, pixels[26, 12])
    }

    @Test
    fun resolvesFontNamesForShapingAndConditionalRenderingWithinEachRender() = svgRasterTest {
        val font = Base64.decode(squarePeriodFont)
        val svg = """
            <svg width="40" height="24">
                <switch>
                    <g requiredFonts="'Test Alias'">
                        <text x="2" y="20" font-size="16" font-family="'test alias', sans-serif">.</text>
                        <text x="20" y="20" font-size="16" font-family="'Test Alias', sans-serif" font-weight="600" font-style="italic">.</text>
                    </g>
                    <rect width="40" height="24" fill="red"/>
                </switch>
            </svg>
        """.trimIndent().encodeToByteArray()
        val requests = mutableListOf<Triple<String, Int, Boolean>>()
        val resolver = SvgFontResolver { family, weight, italic ->
            requests.add(Triple(family, weight, italic))
            font.takeIf { family.equals("Test Alias", ignoreCase = true) }
        }
        fun raster(maxBytes: Int, fontResolver: SvgFontResolver = resolver) = assertNotNull(renderSvgImage(
            svg,
            SvgParseOptions { this.maxBytes = maxBytes },
            SvgRenderOptions {
                maxLayoutSide = 40
                maxRasterSide = 40
                this.fontResolver = fontResolver
            },
        )).bitmap.toPixelMap()

        val pixels = raster(font.size * 2)
        assertEquals(Color.Black, pixels[8, 12])
        assertEquals(Color.Black, pixels[28, 12])
        assertEquals(listOf(Triple("Test Alias", 400, false), Triple("Test Alias", 600, true)), requests)

        val limited = raster(font.size)
        assertEquals(Color.Black, limited[8, 12])
        assertEquals(Color.Transparent, limited[28, 12])
        val oversized = raster(font.size - 1)
        assertEquals(Color.Red, oversized[8, 12])
        val invalid = raster(font.size) { _, _, _ -> byteArrayOf(1, 2, 3, 4) }
        assertEquals(Color.Red, invalid[8, 12])
    }

    @Test
    fun fontSynthesisControlsSyntheticWeightAndStyleAndFontOpticalSizingCascades() = svgRasterTest {
        val font = Base64.decode(squarePeriodFont)
        val resolver = SvgFontResolver { family, _, _ ->
            font.takeIf { family.equals("Kanvas Test", ignoreCase = true) }
        }
        fun renderCell(extraCss: String): IntArray {
            val svg = """
                <svg xmlns="http://www.w3.org/2000/svg" width="32" height="32">
                    <style>
                        @supports (font-synthesis: weight style) and (font-optical-sizing: none) {
                            text { font-family: 'Kanvas Test'; font-size: 20px; $extraCss }
                        }
                    </style>
                    <text x="6" y="26">.</text>
                </svg>
            """.trimIndent()
            val pm = assertNotNull(
                renderSvgImage(svg, renderOptions = SvgRenderOptions { maxRasterScale = 1f; fontResolver = resolver }),
            ).bitmap.toPixelMap()
            return IntArray(pm.width * pm.height) { i -> pm[i % pm.width, i / pm.width].toArgb() }
        }

        val regular = renderCell("font-weight: 400; font-style: normal;")
        val synthBoth = renderCell("font-weight: 700; font-style: italic;")
        val synthNone = renderCell("font-weight: 700; font-style: italic; font-synthesis: none;")
        val synthWeightOnly = renderCell("font-weight: 700; font-style: italic; font-synthesis: weight;")
        val regularBold = renderCell("font-weight: 700; font-style: normal;")
        val synthStyleOnly = renderCell("font-weight: 700; font-style: italic; font-synthesis: style;")
        val regularItalic = renderCell("font-weight: 400; font-style: italic;")
        // `font` shorthand resets font-optical-sizing to auto, NOT font-synthesis-* (CSS Fonts 4 §8).
        val preservedAfterFontShorthand = renderCell("font-synthesis: none; font: italic 700 20px 'Kanvas Test';")
        // Duplicate keyword in font-synthesis is invalid and must be ignored.
        val invalidDuplicateIgnored = renderCell("font-synthesis: none; font-synthesis: weight weight; font-weight: 700; font-style: italic;")

        assertTrue(!regular.contentEquals(synthBoth), "Default auto synthesis should embolden and shear regular face")
        assertTrue(regular.contentEquals(synthNone), "font-synthesis: none must disable both fake bold and fake italic")
        assertTrue(regularBold.contentEquals(synthWeightOnly), "font-synthesis: weight must embolden without italic shear")
        assertTrue(regularItalic.contentEquals(synthStyleOnly), "font-synthesis: style must shear without fake bold")
        assertTrue(regular.contentEquals(preservedAfterFontShorthand), "font shorthand must not reset font-synthesis")
        assertTrue(regular.contentEquals(invalidDuplicateIgnored), "Invalid duplicate font-synthesis must not override prior none")
    }

    @Test
    fun cssFontsResolveAgainstTheirBaseAndSkipCorruptOrUnsupportedSources() = svgRasterTest {
        val woff = Base64.decode(squarePeriodWoff)
        val broken = woff.copyOf().apply { this[244] = 0 }
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="24" xml:base="assets/">
                <style xml:base="fonts/">
                    @font-face { font-family: Alias; src: url(skip.eot) format('embedded-opentype'),
                        url(broken.woff) format('woff'), url(square.woff) format('woff'); }
                </style>
                <switch>
                    <g requiredFonts="Alias" font-family="Alias" font-size="16">
                        <text x="2" y="20">.</text><text x="20" y="20">.</text>
                    </g>
                    <rect width="40" height="24" fill="red"/>
                </switch>
            </svg>
        """.trimIndent().encodeToByteArray()
        val calls = mutableListOf<String>()
        fun raster(limit: Int) = assertNotNull(renderSvgImage(
            svg,
            SvgParseOptions { maxBytes = limit },
            SvgRenderOptions {
                maxLayoutSide = 40
                maxRasterSide = 40
                imageResolver = SvgImageResolver { href ->
                    calls.add(href)
                    when (href) {
                        "assets/fonts/broken.woff" -> SvgImageResource("font/woff", broken)
                        "assets/fonts/square.woff" -> SvgImageResource("font/woff", woff)
                        else -> null
                    }
                }
            },
        )).bitmap.toPixelMap()
        val pixels = raster(4096)
        assertEquals(listOf("assets/fonts/broken.woff", "assets/fonts/square.woff"), calls)
        assertEquals(Color.Black, pixels[8, 12])
        assertEquals(Color.Black, pixels[28, 12])
        assertEquals(Color.Transparent, pixels[18, 12])
        assertEquals(Color.Red, raster(woff.size * 2)[8, 12])
        val unavailable = assertNotNull(renderSvgImage(
            svg,
            SvgParseOptions { maxBytes = 4096 },
            SvgRenderOptions { maxLayoutSide = 40; maxRasterSide = 40 },
        )).bitmap.toPixelMap()
        assertEquals(Color.Red, unavailable[8, 12])
    }

    @Test
    fun sidewaysWrappedAndPreformattedColumnsMatchRotatedLines() = svgRasterTest {
        val font = Base64.decode(squarePeriodFont)
        fun pixels(body: String) = assertNotNull(parseSvgDocument("""
            <svg width="80" height="112" font-family="Squares" font-size="16" style="line-height:20px">$body</svg>
        """.trimIndent())).renderResult(SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { _, _, _ -> font }
        }).getOrThrow().bitmap.toPixelMap()
        val stretched = pixels("""
            <text x="60" y="8" writing-mode="vertical-lr" textLength="24" lengthAdjust="spacingAndGlyphs">...</text>
        """)
        assertEquals(Color.Black, stretched[58, 28])
        assertEquals(Color.Transparent, stretched[58, 34])
        assertEquals(Color.Transparent, stretched[52, 28])
        val rotated = pixels("""
            <text transform="translate(80 0) rotate(90)"><tspan x="8" y="24.8">...</tspan><tspan x="8" y="44.8">...</tspan></text>
        """)
        for (layout in listOf("inline-size:54px;line-break:anywhere", "white-space:pre-line")) {
            val value = if (layout.startsWith("inline")) "......" else "...&#10;..."
            val actual = pixels("""<text x="60" y="8" writing-mode="vertical-rl" style="$layout">$value</text>""")
            assertEquals(Color.Black, actual[58, 15])
            assertEquals(Color.Black, actual[38, 15])
            for (y in 0 until 112) for (x in 0 until 80) assertEquals(rotated[x, y], actual[x, y], "$layout ($x,$y)")
        }
    }

    @Test
    fun uprightFallbackGlyphUsesItsOwnFontCenter() = svgRasterTest {
        val text = """
            <svg width="24" height="24">
                <text x="12" y="2" font-size="16" font-family="Alias" writing-mode="vertical-rl" text-orientation="upright">H</text>
            </svg>
        """.trimIndent().encodeToByteArray()
        val font = Base64.decode(squarePeriodFont)
        val changedMetrics = font.copyOf().apply {
            // The OS/2 table starts at 296. Change sTypoAscender from 800 to 1056.
            this[296 + 68] = 4
        }
        fun render(fontBytes: ByteArray) = assertNotNull(renderSvgImage(
            text,
            SvgParseOptions { maxBytes = 4096 },
            SvgRenderOptions {
                maxLayoutSide = 24
                maxRasterSide = 24
                fontResolver = SvgFontResolver { _, _, _ -> fontBytes }
            },
        )).bitmap.toPixelMap()
        val actual = render(font)
        val changed = render(changedMetrics)
        assertTrue((0 until 24).any { y -> (0 until 24).any { x -> actual[x, y].alpha > 0f } })
        for (y in 0 until 24) for (x in 0 until 24) assertEquals(actual[x, y], changed[x, y], "($x,$y)")
    }

    @Test
    fun cssFontDataUrlsRenderWoffAndTrueTypeWithTheSameMetrics() = svgRasterTest {
        fun pixels(format: String, mime: String, base64: String) = assertNotNull(renderSvgImage(
            """
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="24">
                <style>@font-face { font-family: Alias; src: url('data:$mime;base64,$base64') format('$format'); }</style>
                <switch>
                    <text requiredFonts="Alias" font-family="Alias" font-size="16" x="2" y="20">.</text>
                    <rect width="40" height="24" fill="red"/>
                </switch>
            </svg>
        """.trimIndent().encodeToByteArray(),
            SvgParseOptions { maxBytes = 4096 },
            SvgRenderOptions { maxLayoutSide = 40; maxRasterSide = 40 },
        )).bitmap.toPixelMap()
        val compressed = pixels("woff", "font/woff", squarePeriodWoff)
        val original = pixels("truetype", "font/ttf", squarePeriodFont)
        assertEquals(Color.Black, compressed[8, 12])
        for (y in 0 until 24) for (x in 0 until 40) assertEquals(original[x, y], compressed[x, y])
    }

    @Test
    fun embeddedSvgImageDoesNotInheritHostFontResolver() = svgRasterTest {
        val font = Base64.decode(squarePeriodFont)
        val inner = """<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24"><switch><text requiredFonts="Secret" font-family="Secret" font-size="16" x="2" y="20">.</text><rect width="24" height="24" fill="lime"/></switch></svg>"""
        val encoded = Base64.encode(inner.encodeToByteArray())
        val outer = """<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24"><image width="24" height="24" href="data:image/svg+xml;base64,$encoded"/></svg>""".encodeToByteArray()
        var calls = 0
        val pixels = assertNotNull(renderSvgImage(
            outer,
            SvgParseOptions { maxBytes = 8192 },
            SvgRenderOptions {
                maxLayoutSide = 24
                maxRasterSide = 24
                fontResolver = SvgFontResolver { _, _, _ ->
                    calls++
                    font
                }
            },
        )).bitmap.toPixelMap()
        assertEquals(0, calls)
        assertEquals(Color.Green, pixels[8, 12])
    }

    @Test
    fun cssFontFaceWithUnicodeRangeAndWeightRangeResolvesWebFont() = svgRasterTest {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="24">
                <style>
                    @font-face {
                        font-family: RangeAlias;
                        font-weight: 100 900;
                        unicode-range: U+002E;
                        src: url('data:font/woff;base64,$squarePeriodWoff') format('woff');
                    }
                </style>
                <text font-family="RangeAlias" font-weight="700" font-size="16" x="2" y="20">.</text>
            </svg>
        """.trimIndent().encodeToByteArray()
        val pixels = assertNotNull(renderSvgImage(
            svg,
            SvgParseOptions { maxBytes = 4096 },
            SvgRenderOptions { maxLayoutSide = 40; maxRasterSide = 40 },
        )).bitmap.toPixelMap()
        assertEquals(Color.Black, pixels[8, 12])
    }
}

// The same square-period font packed with compressed and uncompressed WOFF tables.
private val squarePeriodWoff = """
    d09GRgABAAAAAAJgAAoAAAAAAtwAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAABPUy8yAAAA9AAAAC4AAABgRQ5FsmNtYXAAAAEkAAAA
    KQAAADQADACBZ2x5ZgAAAVAAAAAaAAAAGiQDovtoZWFkAAABbAAAACsAAAA2Yv5DzmhoZWEAAAGYAAAAHgAAACQHCgOfaG10eAAA
    AbgAAAAGAAAABgRlAABsb2NhAAABwAAAAAYAAAAGAA0AAG1heHAAAAHIAAAAFgAAACAABAAGbmFtZQAAAeAAAAByAAAA0g4/JM5w
    b3N0AAACVAAAAAwAAAAgAAMAAHicY2BmfsE4gYGVgYWBMGBE5tgDAZDSY9BjVvhvwcDArMBwAk29AgMDAPGZBUcAAHicY2BgYGJg
    YGAGYhEgyQimWRgUgDQLEIL4ev//Q8j/l8F8BgBRCAaKAAAAAAEAfQAAA2sC7gADAAAzESERfQLuAu79EgAAAHicY2BkYGAA4pu3
    P0rH89t8ZWBmfsGADmoZGJizmd4BWcwMTCABAPWoBzAAeJxjYGRgYFb4bwEkXzDUMtQyZzMARVAAIwBdcgOxAAAD6AAAAH0AAAAA
    AAAADQAAeJxjYGRgYGBiYGEA0SAWGgAAARIACwAAeJxjYGBgY/BjYGZgZOFkYGQQY2CAspkY+IA8CJuZQY1BBcpmQWKzAlV4Qdls
    QNEEBm+GRIY8hjIgWcygwBDCkAqkSxiCgHQ6QylDDlC8CIcaBTRVYUBeEVAmkyEfqFqBwZBBj8EARS9Mpy6qTgD5VBsmAAB4nGNg
    ZsALAAB9AAQ=
""".filterNot(Char::isWhitespace)

// Original TrueType fixture. Its only visible glyph maps a period to a square extending above the baseline.
internal val squarePeriodFont = """
    AAEAAAAKAIAAAwAgT1MvMkUORbIAAAEoAAAAYGNtYXAADACBAAABkAAAADRnbHlmJAOi+wAAAcwAAAAaaGVhZGL+Q84AAACs
    AAAANmhoZWEHCgOfAAAA5AAAACRobXR4BGUAAAAAAYgAAAAGbG9jYQANAAAAAAHEAAAABm1heHAABAAGAAABCAAAACBuYW1l
    Dj8kzgAAAegAAADScG9zdAADAAAAAAK8AAAAIAABAAAAAQAA2dvxG18PPPUAAwPoAAAAAAAAAAAAAAAAAAAAAAB9AAADawLu
    AAAAAwACAAAAAAAAAAEAAAMg/zgAAAPoAH0AfQNrAAEAAAAAAAAAAAAAAAAAAAABAAEAAAACAAQAAQAAAAAAAgAAAAAAAAAA
    AAAAAAAAAAAAAwPoAZAABQAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAPz8/PwAA
    AC4ALgMg/zgAAAMgAMgAAAAAAAAAAAAAAAAAAAAgAAAD6AAAAH0AAAAAAAIAAAADAAAAFAADAAEAAAAUAAQAIAAAAAQABAAB
    AAAALv//AAAALv///9MAAQAAAAAAAAAAAA0AAAABAH0AAANrAu4AAwAAMxEhEX0C7gLu/RIAAAAAAAAGAE4AAwABBAkAAQAW
    AAAAAwABBAkAAgAOABYAAwABBAkAAwAmACQAAwABBAkABAAmACQAAwABBAkABQAWAEoAAwABBAkABgAkAGAASwBhAG4AdgBh
    AHMAIABUAGUAcwB0AFIAZQBnAHUAbABhAHIASwBhAG4AdgBhAHMAIABUAGUAcwB0ACAAUgBlAGcAdQBsAGEAcgBWAGUAcgBz
    AGkAbwBuACAAMQAuADAASwBhAG4AdgBhAHMAVABlAHMAdAAtAFIAZQBnAHUAbABhAHIAAAADAAAAAAAAAAAAAAAAAAAAAAAA
    AAAAAAAAAAAAAAAA
""".filterNot(Char::isWhitespace)
