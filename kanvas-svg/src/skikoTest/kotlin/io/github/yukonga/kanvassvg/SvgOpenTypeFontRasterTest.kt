package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.jetbrains.skia.impl.use

class SvgOpenTypeFontRasterTest {
    @Test
    fun fontVariantsAndFeatureSettingsSelectAlternateGlyphs() = svgRasterTest {
        val pixels = render(188, """
            <svg xmlns="http://www.w3.org/2000/svg" width="32" height="188" font-family="Fixture" font-size="20">
              <style>
                .numeric { font-variant-numeric: tabular-nums; font-variant-numeric: tabular-nums proportional-nums }
                .alternate { --options: 'salt' 2; font-feature-settings: var(--options) }
              </style>
              <text x="2" y="20">fi</text>
              <g style="font-variant-ligatures: none">
                <text x="2" y="40"><tspan>fi</tspan></text>
                <text x="2" y="60" style="font-feature-settings: 'liga' off, 'l\69 ga' on">fi</text>
                <text x="2" y="80" style="font-variant: discretionary-ligatures">ff</text>
                <text x="2" y="160" style="font: 20px Fixture">fi</text>
              </g>
              <text x="2" y="100" class="numeric">0</text>
              <text x="2" y="120" class="alternate">0</text>
              <text x="2" y="140" style="font-feature-settings: 'TNUM'">0</text>
              <text x="2" y="180" font-variant-ligatures="none">fi</text>
            </svg>
        """)
        for (baseline in listOf(20, 60, 80, 100, 120, 160, 180)) {
            assertEquals(Color.Black, pixels[7, baseline - 12], "alternate glyph at baseline $baseline")
        }
        for (baseline in listOf(40, 140)) {
            assertEquals(Color.Transparent, pixels[7, baseline - 12])
            assertEquals(Color.Black, pixels[5, baseline - 4], "default glyph at baseline $baseline")
        }
    }

    @Test
    fun fractionalAdvancesDoNotAccumulateRoundingBeforeWrapping() = svgRasterTest {
        val pixels = render(112, """
            <svg width="112" height="48" font-family="Fixture" font-size="16">
                <text x="2" y="20" inline-size="97" style="word-break:break-all;line-height:20px">VVVVVVVVVV</text>
            </svg>
        """)
        // Ten 600-unit advances at 16px total 96px, not ten individually rounded pixels of advance.
        // The last glyph spans x=90..92.4 and y=15.2..18.4 in the fixture's design space.
        assertEquals(Color.Black, pixels[91, 17])
        assertEquals(Color.Transparent, pixels[4, 37])
    }

    @Test
    fun missingGlyphUsesTheNextDeclaredFamilyBeforeSystemFallback() = svgRasterTest {
        val square = Base64.decode(squarePeriodFont)
        val doc = assertNotNull(parseSvgDocument("""
            <svg width="80" height="60" font-size="16" font-family="Fixture, Squares">
                <text x="2" y="20">.</text>
                <text x="2" y="44" font-family="Squares">.</text>
                <text x="36" y="20">V</text>
            </svg>
        """.trimIndent()))
        val pixels = doc.renderResult(SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { family, _, _ -> if (family == "Squares") square else fixture }
        }).getOrThrow().bitmap.toPixelMap()
        assertEquals(Color.Black, pixels[9, 11])
        for (y in 0 until 24) for (x in 0 until 24) assertEquals(pixels[x, y + 24], pixels[x, y])
        assertEquals(Color.Black, pixels[39, 17])
        assertEquals(Color.Transparent, pixels[44, 11])

        // In a single span the advances must be 12, 20, 12, not the system period's width.
        val mixed = mixedText("Fixture, Squares", "V.V")
        assertEquals(Color.Black, mixed[5, 16])
        assertEquals(Color.Black, mixed[24, 10])
        assertEquals(Color.Transparent, mixed[33, 10])
        assertEquals(Color.Black, mixed[37, 16])
        assertEquals(Color.Transparent, mixed[37, 10])
    }

    @Test
    fun webFacesIntersectRangesWithGlyphCoverageBeforeAndAfterThePrimary() = svgRasterTest {
        val square = Base64.decode(squarePeriodFont)
        val loads = mutableListOf<String>()
        val pixels = assertNotNull(renderSvgImage("""
            <svg xmlns="http://www.w3.org/2000/svg" width="44" height="96" font-size="20">
                <style>
                    @font-face { font-family: Excluded; src: url(excluded.ttf); unicode-range: U+0066 }
                    @font-face { font-family: Composite; src: url(bars.ttf) format('truetype'); unicode-range: U+0056, U+0065 }
                    @font-face { font-family: Composite; src: url(ligatures.ttf) format('truetype'); unicode-range: U+0066, U+0069 }
                    @font-face { font-family: Composite; src: url(period.ttf) format('truetype'); unicode-range: U+0056 }
                </style>
                <text x="2" y="20" font-family="Squares, Excluded, Clusters">V</text>
                <text x="2" y="44" font-family="Composite, Fixture">Vfi</text>
                <text x="2" y="68" font-family="Squares, Composite, Parts">e&#x301;</text>
                <text x="2" y="92" font-family="Parts">e&#x301;</text>
            </svg>
        """.trimIndent(), renderOptions = SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { name, _, _ ->
                when (name) {
                    "Squares" -> square
                    "Clusters" -> clustersFont
                    "Parts" -> partsFont
                    "Fixture" -> fixture
                    else -> null
                }
            }
            imageResolver = SvgImageResolver { href ->
                loads.add(href)
                SvgImageResource("font/ttf", when (href) {
                    "bars.ttf" -> clustersFont
                    "period.ttf" -> square
                    else -> fixture
                })
            }
        })).bitmap.toPixelMap()
        assertEquals(listOf("period.ttf", "bars.ttf", "ligatures.ttf"), loads)
        for (baseline in listOf(20, 44)) {
            assertEquals(Color.Black, pixels[12, baseline - 10])
            assertEquals(Color.Transparent, pixels[5, baseline - 4])
        }
        assertEquals(Color.Black, pixels[23, 32])
        // The bars face can compose e-acute, but the mark is outside its range.
        for (y in 0 until 24) for (x in 0 until 24) assertEquals(pixels[x, 72 + y], pixels[x, 48 + y])
    }

    @Test
    fun installedFallbackFollowsTheBaseFontsGapAndMatchesResidualMarks() = svgRasterTest {
        val resources = SvgFontResources(SvgFontResolver { name, _, _ ->
            if (name == "Fixture") fixture else Base64.decode(squarePeriodFont)
        }, 4096)
        val matching = SvgDocumentFonts(SvgNode("svg", emptyMap(), emptyList()), emptyList())
        try {
            val complete = shape("Squares", "V\u0307", matching, resources) { point ->
                when (point) {
                    'V'.code -> fixture
                    0x307 -> clustersFont
                    else -> null
                }
            }
            assertEquals(listOf("Kanvas Clusters"), complete)
            for (family in listOf("Squares", "Fixture")) {
                val split = shape(family, "V\u0301", matching, resources) { point ->
                    when (point) {
                        'V'.code -> fixture
                        0x301 -> partsFont
                        else -> null
                    }
                }
                assertEquals(listOf("Kanvas OT Fixture", "Kanvas Parts"), split)
            }
        } finally {
            resources.close()
        }
    }

    @Test
    fun variationTablesIncludingAbsentMappingsAreChargedOnceAcrossLayouts() = svgRasterTest {
        val resources = SvgFontResources(SvgFontResolver { name, _, _ ->
            when (name) {
                "Parts" -> partsFont
                "Clusters" -> clustersFont
                else -> fixture
            }
        }, 8192)
        // Parts has a 76-byte cmap without a format 14; Clusters has a 318-byte cmap.
        // A second read of either table, or reading another face, exceeds this allowance.
        fun renderFonts() = SvgDocumentFonts(SvgNode("svg", emptyMap(), emptyList()), emptyList(), work = SvgFontWork(cmapBytes = 400))
        try {
            val matching = renderFonts()
            repeat(2) {
                assertEquals(listOf("Kanvas Clusters"), shape("Parts, Clusters", "\u2764\uFE0F", matching, resources))
            }
            val failure = assertFailsWith<IllegalArgumentException> {
                shape("Fixture, Clusters", "0\uFE0F", matching, resources)
            }
            assertEquals("SVG font table work exceeds limits", failure.message)
            assertEquals(listOf("Kanvas Clusters"), shape("Fixture, Clusters", "0\uFE0F", renderFonts(), resources))
        } finally {
            resources.close()
        }
    }

    private fun shape(
        families: String, text: String, matching: SvgDocumentFonts, resources: SvgFontResources,
        installed: (Int) -> ByteArray? = { null },
    ): List<String> {
        val spec = SkikoTextFont(SvgStyle(mapOf("font-family" to families), null))
        val primary = spec.FontList(resources, matching)
        val shaper = SkikoTextShaping(resources, matching) { _, _, _, point -> installed(point)?.let { svgLoadFont(it, 400, false) } }
        val runs = ArrayList<SkikoGlyphRun>()
        try {
            primary.selectPrimary()
            shaper.span(text, primary, spec, 0, emptyMap(), runs, null)
            return runs.map { run ->
                assertTrue(run.glyphs.isNotEmpty() && run.glyphs.all { it != 0.toShort() }, "Missing glyph in $text")
                assertNotNull(run.font.typeface).use { it.familyName }
            }
        } finally {
            for (run in runs) run.close()
            shaper.close()
            primary.close()
        }
    }

    @Test
    fun repeatedAliasesDoNotPreventALateDeclaredMatch() = svgRasterTest {
        val square = Base64.decode(squarePeriodFont)
        val families = (1..80).joinToString(",") { "Alias$it" } + ",A".repeat(20_000) + ",Squares"
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="48" height="24">
                <text font-family="$families" font-size="20" x="2" y="20">V.V</text>
            </svg>
        """.trimIndent()))
        val pixels = doc.renderResult(SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { family, _, _ -> if (family == "Squares") square else fixture }
        }).getOrThrow().bitmap.toPixelMap()
        assertEquals(Color.Black, pixels[5, 16])
        assertEquals(Color.Black, pixels[24, 10])
        assertEquals(Color.Black, pixels[37, 16])
    }

    @Test
    fun repeatedUnmatchedLigaturePrefixesConsumeTheGlyphSearchBudget() = svgRasterTest {
        val prefix = "V".repeat(1_024)
        val candidates = (1..8).joinToString("") { """<glyph unicode="$prefix$it"/>""" }
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="32" height="24">
                <defs><font><font-face font-family="Prefixes"/>$candidates</font></defs>
                <text font-family="Prefixes, Fixture" font-size="20" x="2" y="20">$prefix${"V".repeat(128)}</text>
            </svg>
        """.trimIndent()))
        val failure = assertNotNull(doc.renderResult(SvgRenderOptions {
            fontResolver = SvgFontResolver { _, _, _ -> fixture }
        }).failureOrNull())
        assertEquals(SvgFailureReason.RenderLimitExceeded, failure.reason)
    }

    @Test
    fun fallbackRevisitsEarlierFamiliesAndRetainsLigatures() = svgRasterTest {
        val pixels = mixedText("Squares, Fixture, Clusters", ".fi?V.")
        // The fallback fi ligature is a single upper rectangle 12px wide in advance.
        // Clusters supplies '?' and also has a different V, but Fixture wins again for V.
        assertEquals(Color.Black, pixels[12, 10])
        assertEquals(Color.Black, pixels[27, 8])
        assertEquals(Color.Transparent, pixels[25, 16])
        assertEquals(Color.Black, pixels[44, 10])
        assertEquals(Color.Black, pixels[53, 16])
        assertEquals(Color.Transparent, pixels[53, 10])
        assertEquals(Color.Black, pixels[72, 10])
    }

    @Test
    fun combiningClusterChoosesACompleteFaceOrItsCanonicalGlyph() = svgRasterTest {
        val pixels = mixedText("Fixture, Squares, Clusters, Parts", "V&#x307;V.e&#x301;V")
        // Only Clusters has both V and the dot above. The next plain V reverts to Fixture.
        assertEquals(Color.Black, pixels[12, 10])
        assertEquals(Color.Transparent, pixels[5, 16])
        assertEquals(Color.Black, pixels[21, 16])
        assertEquals(Color.Black, pixels[40, 10])
        // Clusters has precomposed e-acute but no acute mark. Parts has both components.
        assertEquals(Color.Black, pixels[57, 8])
        assertEquals(Color.Transparent, pixels[57, 16])
        assertEquals(Color.Black, pixels[69, 16])
    }

    @Test
    fun supplementaryAndJoinedEmojiDoNotDisplaceDeclaredPunctuation() = svgRasterTest {
        val pixels = mixedText("Parts, Fixture, Squares, Clusters", "&#x2764;&#x200d;&#x1f525;.&#x1f600;V")
        // Parts has the heart only. The joined sequence in Clusters is a 20px upper bar.
        assertEquals(Color.Black, pixels[12, 8])
        assertEquals(Color.Transparent, pixels[12, 16])
        assertEquals(Color.Black, pixels[32, 10])
        assertEquals(Color.Black, pixels[52, 10])
        assertEquals(Color.Black, pixels[61, 16])
        assertEquals(Color.Transparent, pixels[61, 10])

        // Even when no declared face covers the emoji, the anchored suffix uses the
        // declared fonts. Its position is independent of installed emoji availability.
        val suffix = mixedText("Fixture, Squares", "&#x1f600;.V", x = 90, anchor = "end")
        assertEquals(Color.Black, suffix[68, 10])
        assertEquals(Color.Black, suffix[81, 16])
        assertEquals(Color.Transparent, suffix[81, 10])
    }

    @Test
    fun variationSelectorsUseDeclaredDefaultAndAlternateSequenceMappings() = svgRasterTest {
        val pixels = mixedText("Parts, Fixture, Squares, Clusters", "&#x2764;&#xfe0f;0&#xfe0f;0.")
        // Parts has the plain heart and Fixture has zero. Only Clusters maps the
        // two variation sequences, one via a default and one via an alternate glyph.
        assertEquals(Color.Transparent, pixels[5, 10])
        assertEquals(Color.Black, pixels[12, 10])
        assertEquals(Color.Black, pixels[28, 10])
        assertEquals(Color.Black, pixels[37, 16])
        assertEquals(Color.Transparent, pixels[37, 10])
        assertEquals(Color.Black, pixels[56, 10])
    }

    @Test
    fun bidiControlsDoNotChangeTheFaceOfPreservedSpaces() = svgRasterTest {
        val pixels = mixedText("Clusters, Squares, Fixture", ".&#x200e;  fi.")
        // Two 400-unit spaces in Clusters advance 16px; LRM advances nothing.
        assertEquals(Color.Black, pixels[12, 10])
        assertEquals(Color.Transparent, pixels[34, 8])
        assertEquals(Color.Black, pixels[43, 8])
        assertEquals(Color.Transparent, pixels[43, 16])
        assertEquals(Color.Black, pixels[60, 10])
    }

    private fun mixedText(families: String, text: String, x: Int = 2, anchor: String = "start") = assertNotNull(renderSvgImage(
        """<svg xmlns="http://www.w3.org/2000/svg" width="96" height="24">
            <text x="$x" y="20" text-anchor="$anchor" font-size="20" font-family="$families" style="white-space:pre">$text</text>
        </svg>""",
        renderOptions = SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { family, _, _ ->
                when (family) {
                    "Fixture" -> fixture
                    "Squares" -> Base64.decode(squarePeriodFont)
                    "Clusters" -> clustersFont
                    "Parts" -> partsFont
                    else -> null
                }
            }
        },
    )).bitmap.toPixelMap()

    @Test
    fun variationSettingsAffectGlyphOutlinesAndAdvances() = svgRasterTest {
        val pixels = render(128, """
            <svg xmlns="http://www.w3.org/2000/svg" width="32" height="128" font-family="Fixture" font-size="20"
                 style="font-variation-settings: 'TEST' 4">
              <text x="2" y="20" style="font-variation-settings: normal">V</text>
              <text x="2" y="40" style="font-variation-settings: 'TEST' 0, 'junk' 1, 'TEST' calc(.25 + .75)">V</text>
              <text x="2" y="60" style="font-variation-settings: 'test' 1, 'TEST' -4">V</text>
              <text x="2" y="80">V</text>
              <text x="2" y="100" style="font: 20px Fixture">V</text>
              <text x="30" y="120" text-anchor="end">V</text>
            </svg>
        """)
        for (baseline in listOf(20, 60, 100)) {
            assertEquals(Color.Black, pixels[5, baseline - 4], "glyph at baseline $baseline")
            assertEquals(Color.Transparent, pixels[13, baseline - 4], "default axis width at baseline $baseline")
        }
        for (baseline in listOf(40, 80)) {
            assertEquals(Color.Black, pixels[13, baseline - 4], "varied axis width at baseline $baseline")
        }
        assertEquals(Color.Black, pixels[17, 116], "the wide glyph advances farther before end anchoring")
    }

    private fun render(side: Int, svg: String) = assertNotNull(renderSvgImage(
        svg.trimIndent().encodeToByteArray(),
        SvgParseOptions { maxBytes = 16_384 },
        SvgRenderOptions {
            maxLayoutSide = side
            maxRasterSide = side
            fontResolver = SvgFontResolver { _, _, _ -> fixture }
        },
    )).bitmap.toPixelMap()
}

// Original TrueType fixture with rectangular glyphs, GSUB alternates and a custom TEST axis.
private val fixture = Base64.decode("""
    AAEAAAAPAIAAAwBwR1NVQm8ScK4AAASkAAAAykhWQVJA4UFlAAAFcAAAAENPUy8yRUJErQAAAXgAAABgU1RBVFVOU2wAAAW0
    AAAAHGNtYXABBADnAAAB/AAAAExmdmFyVFhUcgAABdAAAAAkZ2x5Zt8RtwgAAAJcAAAAzGd2YXLKmUfnAAAF9AAAAD5oZWFk
    WrOlMgAAAPwAAAA2aGhlYQamAvgAAAE0AAAAJGhtdHgWEgTiAAAB2AAAACRsb2NhAMwBAAAAAkgAAAAUbWF4cAALAAYAAAFY
    AAAAIG5hbWXbez8DAAADKAAAASlwb3N0NOeRGwAABFQAAABQAAEAAAABAABQRqMZXw889QADA+gAAAAAfCWwgAAAAAB8JbCA
    AGQAZALuAu4AAAADAAIAAAAAAAAAAQAAA1L/OAAAA1IAZABkAu4AAQAAAAAAAAAAAAAAAAAAAAkAAQAAAAkABAABAAAAAAAC
    AAAAAAAAAAAAAAAAAAAAAAADAnQBkAAFAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAA
    AAA/Pz8/AAAAMABpA1L/OAAAA1IAyAAAAAAAAAAAAAAAAAAAACAAAgJYAAACWABkAlgAZAJYAGQCWABkAlgAZAJYAGQDUgIm
    AlgAZAAAAAIAAAADAAAAFAADAAEAAAAUAAQAOAAAAAoACAACAAIAMABWAGYAaf//AAAAMABWAGYAaf///9X/sv+b/5kAAQAA
    AAAAAAAAAAAAAAAAAAwAGAAmADQAQABOAFoAZgABAGQAZAD6ASwAAwAANzUzFWSWZMjIAAABAGQAZAD6ASwAAwAANzUzFWSW
    ZMjIAAABAGQBwgGQAu4AAwAAExEhEWQBLAHCASz+1AAAAQBkAcIBkALuAAMAABMRIRFkASwBwgEs/tQAAAEAZABkAPoBLAAD
    AAA3NTMVZJZkyMgAAAEAZAHCAZAC7gADAAATESERZAEsAcIBLP7UAAABAiYAZALuASwAAwAAJTUzFQImyGTIyAABAGQAZAD6
    ASwAAwAANzUzFWSWZMjIAAAAAAwAlgABAAAAAAABABEAAAABAAAAAAACAAcAEQABAAAAAAADABEAAAABAAAAAAAEABEAAAAB
    AAAAAAAGAA8AGAABAAAAAAEAAAoAJwADAAEECQABACIAMQADAAEECQACAA4AUwADAAEECQADACIAMQADAAEECQAEACIAMQAD
    AAEECQAGAB4AYQADAAEECQEAABQAf0thbnZhcyBPVCBGaXh0dXJlUmVndWxhckthbnZhc09URml4dHVyZVRlc3QgU2hhcGUA
    SwBhAG4AdgBhAHMAIABPAFQAIABGAGkAeAB0AHUAcgBlAFIAZQBnAHUAbABhAHIASwBhAG4AdgBhAHMATwBUAEYAaQB4AHQA
    dQByAGUAVABlAHMAdAAgAFMAaABhAHAAZQAAAAACAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAkAAABJAEwAwAEC
    ABMBAwEEADkHZmYuZGxpZwl6ZXJvLnRudW0JemVyby5zYWx0AAEAAAAKACoAXAACREZMVAAObGF0bgAOAAQAAAAA//8ABAAA
    AAEAAgADAARkbGlnABpsaWdhACBzYWx0ACZ0bnVtACwAAAABAAEAAAABAAAAAAABAAMAAAABAAIABAAKACQARABSAAQAAAAB
    AAgAAQAsAAEACAABAAQAAwACAAIABAAAAAEACAABABIAAQAIAAEABAAEAAIAAQABAAEAAQABAAAAAQAIAAEAHAABAAMAAAAB
    AAgAAQAOAAEACAACAAcABgABAAEABQAAAAEAAAAAABQAAAA2AAAAAAAAAAAAAQAAAAwAAQAAABYAAQABAABAAEAAAAIAAQAB
    AAAAAADIAAAACQAAAAAAAAAAAQAAAQABAAgAAQAAABQAAAAAAAAAAlRFU1QBAAAAAAEAAAAQAAIAAQAUAAAACFRFU1QAAAAA
    AAAAAAABAAAAAAEAAAEAAAABAAAAAAAoAAkAAAAAACgAAAAAAAAAAAAAAAAAAAAAAAAAC4ABAAoAB4AAQAADAgECAoBBAcIA
    yIIAAA==
""".filterNot(Char::isWhitespace))

// Original 1000-unit TrueType fixtures. Clusters has right-hand bars (800 advance),
// a heart + ZWJ + fire ligature (1000), a combining dot, e-acute and a format 14 cmap.
private val clustersFont = Base64.decode("""
    AAEAAAALAIAAAwAwR1NVQiKjK3QAAATgAAAAWE9TLzLFp8bXAAABOAAAAGBjbWFw1VBV7AAAAcAAAAE+Z2x5Zo2UGR8AAAMY
    AAAAvGhlYWQvV/GWAAAAvAAAADZoaGVhBRYDjwAAAPQAAAAkaG10eBapA+gAAAGYAAAAKGxvY2EA6QC0AAADAAAAABZtYXhw
    AAwABgAAARgAAAAgbmFtZYkwh80AAAPUAAAA6nBvc3QAAwAAAAAEwAAAACAAAQAAAAEAAB1mcq1fDzz1AAMD6AAAAADnWNZn
    AAAAAOdY1mf+DABkA4QDhAAAAAMAAgAAAAAAAAABAAADhP84AAAD6P4MAGQDhAABAAAAAAAAAAAAAAAAAAAACgABAAAACgAE
    AAEAAAAAAAIAAAAAAAAAAAAAAAAAAAAAAAMC1QGQAAUABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAgAAAQwIA
    gAAAAAAAAAAAAD8/Pz8AAAAg//8DhP84AAADhADIAAAAAAAAAAAAAAAAAAAAIAADAlgAAAGQAAADIAGQAyABkAAAAAADIAGQ
    A+gAZAAA/gwDIABkAlgAZAAAAAQAAAADAAAAJAAAAAUAAACEAAMAAQAAACQAAwAKAAAAqgAEAGAAAAAUABAAAwAEACAAMAA/
    AFYAZQDpAwcgDSdk//8AAAAgADAAPwBWAGUA6QMHIA0nZP///+H/2f/D/6z/nf8f/QDf99ifAAEAAAAAAAAAAAAAAAAAAAAA
    AAAAAAAOAAAAJgAAAAEA/g8AAAAVAAAAHQAAAAEAJ2QAAAAAAQAAMAACAAwAAAAAAJQAAAAAAAAACwAAACAAAAAgAAAAAQAA
    ADAAAAAwAAAACQAAAD8AAAA/AAAAAgAAAFYAAABWAAAAAgAAAGUAAABlAAAAAgAAAOkAAADpAAAACAAAAwcAAAMHAAAABwAA
    IA0AACANAAAABAAAJ2QAACdkAAAAAwAB9SUAAfUlAAAABQAB9gAAAfYAAAAAAgAAAAAAAAAAAA4AHAAcACoAOABFAFIAXgAA
    AAEBkABkArwCvAADAAAlESERAZABLGQCWP2oAAABAZAAZAK8ArwAAwAAJREhEQGQASxkAlj9qAAAAQGQAGQCvAK8AAMAACUR
    IREBkAEsZAJY/agAAAEAZAGQA4QCvAADAAATESERZAMgAZABLP7UAAAB/gwC7v7UA4QAAwAAATUzFf4MyALulpYAAAEAZAH0
    ArwCvAADAAATNSEVZAJYAfTIyAAAAQBkAGQAyAEsAAMAADc1MxVkZGTIyAAAAAAKAH4AAQAAAAAAAQAPAAAAAQAAAAAAAgAH
    AA8AAQAAAAAAAwAOABYAAQAAAAAABAAPAAAAAQAAAAAABgAOABYAAwABBAkAAQAeACQAAwABBAkAAgAOAEIAAwABBAkAAwAc
    AFAAAwABBAkABAAeACQAAwABBAkABgAcAFBLYW52YXMgQ2x1c3RlcnNSZWd1bGFyS2FudmFzQ2x1c3RlcnMASwBhAG4AdgBh
    AHMAIABDAGwAdQBzAHQAZQByAHMAUgBlAGcAdQBsAGEAcgBLAGEAbgB2AGEAcwBDAGwAdQBzAHQAZQByAHMAAAADAAAAAAAA
    AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAAKACQAMgACREZMVAAObGF0bgAOAAQAAAAA//8AAQAAAAFybGlnAAgAAAAB
    AAAAAQAEAAQAAAABAAgAAQAUAAEACAABAAQABgADAAQABQABAAEAAw==
""".filterNot(Char::isWhitespace))

// Parts has a plain heart and separate e and acute glyphs, but no joined or precomposed forms.
internal val partsFont = Base64.decode("""
    AAEAAAAKAIAAAwAgT1MvMsWkbCAAAAEoAAAAYGNtYXBMit7tAAABmAAAAExnbHlmLPo44QAAAfAAAAA0aGVhZC9X8pIAAACs
    AAAANmhoZWEFFgOJAAAA5AAAACRobXR4CDT+cAAAAYgAAAAQbG9jYQAaAA0AAAHkAAAACm1heHAABgAGAAABCAAAACBuYW1l
    vGMxMAAAAiQAAADYcG9zdAADAAAAAAL8AAAAIAABAAAAAQAANPNHc18PPPUAAwPoAAAAAOdY1uUAAAAA51jW5f4MAGQDhAOE
    AAAAAwACAAAAAAAAAAEAAAOE/zgAAAPo/gwAZAOEAAEAAAAAAAAAAAAAAAAAAAAEAAEAAAAEAAQAAQAAAAAAAgAAAAAAAAAA
    AAAAAAAAAAAAAwK8AZAABQAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABBAACAAAAAAAAAAAAAPz8/PwAA
    ACAnZAOE/zgAAAOEAMgAAAAAAAAAAAAAAAAAAAAgAAACWAAAAfQAAAPoAGQAAP4MAAAAAgAAAAMAAAAUAAMAAQAAABQABAA4
    AAAACgAIAAIAAgAgAGUDASdk//8AAAAgAGUDASdk////4f+d/QLYngABAAAAAAAAAAAAAAAAAAAAAAANABoAAAABAGQAZAOE
    ArwAAwAANxEhEWQDIGQCWP2oAAH+DALu/tQDhAADAAABNTMV/gzIAu6WlgAAAAAKAH4AAQAAAAAAAQAMAAAAAQAAAAAAAgAH
    AAwAAQAAAAAAAwALABMAAQAAAAAABAAMAAAAAQAAAAAABgALABMAAwABBAkAAQAYAB4AAwABBAkAAgAOADYAAwABBAkAAwAW
    AEQAAwABBAkABAAYAB4AAwABBAkABgAWAERLYW52YXMgUGFydHNSZWd1bGFyS2FudmFzUGFydHMASwBhAG4AdgBhAHMAIABQ
    AGEAcgB0AHMAUgBlAGcAdQBsAGEAcgBLAGEAbgB2AGEAcwBQAGEAcgB0AHMAAwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
    AAAAAA==
""".filterNot(Char::isWhitespace))
