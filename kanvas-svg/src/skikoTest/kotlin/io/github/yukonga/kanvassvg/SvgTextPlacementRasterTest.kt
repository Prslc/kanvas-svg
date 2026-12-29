package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SvgTextPlacementRasterTest {
    @Test
    fun repeatedShapedLabelsKeepTheirOwnOriginColorAndOpacity() = svgRasterTest {
        val pixels = render("""
            <g font-family="sans-serif" font-size="18">
                <text x="8" y="20" fill="red">AVATAR 123</text>
                <text x="16" y="48" fill="blue">AVATAR 123</text>
                <text x="24" y="76" fill="blue"><tspan opacity=".5">AVATAR 123</tspan></text>
            </g>
        """)
        var opaque = 0
        for (y in 0 until 28) for (x in 0 until 220) {
            val first = pixels[x, y]
            val second = pixels[x + 8, y + 28]
            val faded = pixels[x + 16, y + 56]
            // Compare opacity at the same ink color: native glyph antialiasing depends on foreground luminance.
            assertEquals(second.alpha * .5f, faded.alpha, 1f / 255f, "($x, $y)")
            if (first.alpha == 1f) {
                assertEquals(Color.Red, first)
                assertEquals(Color.Blue, second)
                assertEquals(1f, faded.blue)
                assertEquals(0f, faded.red)
                opaque++
            }
        }
        assertTrue(opaque > 0)
    }

    @Test
    fun repeatedSystemFallbackRunsPreserveClustersAfterEviction() = svgRasterTest {
        val mixed = "AV 中文 سلام &#x1f600;"
        val doc = document("""<text x="8" y="26" font-family="sans-serif" font-size="16">$mixed</text>""")
        val first = doc.renderResult(options).getOrThrow().bitmap.toPixelMap()
        assertTrue((8..180).any { x -> (10..26).any { y -> first[x, y].alpha > 0f } })
        fun compare() {
            val next = doc.renderResult(options).getOrThrow().bitmap.toPixelMap()
            for (y in 0 until 40) for (x in 0 until 230) assertEquals(first[x, y], next[x, y])
        }
        compare()
        // Exercise replacement while labels from earlier layouts remain drawable.
        val other = buildString { repeat(160) { append("<text y='20' font-family='sans-serif' font-size='16'>label $it</text>") } }
        document(other).renderResult(options).getOrThrow()
        compare()
    }

    @Test
    fun nativeDirectionalRunsKeepTheAnchoredEdgeAndFontSizeWhenReused() = svgRasterTest {
        val doc = document("""
            <g font-family="sans-serif" text-anchor="start">
                <text id="small" x="8" y="16" font-size="12">Cafe&#x301; 123</text>
                <text id="large" x="8" y="48" font-size="24">Cafe&#x301; 123</text>
                <text id="rtl" x="222" y="78" direction="rtl" font-size="18">مرحبا بالعالم</text>
            </g>
        """)
        val pixels = assertNotNull(doc.render(options)).bitmap.toPixelMap()
        val smallEnd = (8..220).last { x -> (1..19).any { y -> pixels[x, y].alpha > 0f } }
        val largeEnd = (8..220).last { x -> (23..53).any { y -> pixels[x, y].alpha > 0f } }
        assertTrue(largeEnd > smallEnd + 20)
        assertTrue((120..221).any { x -> (57..85).any { y -> pixels[x, y].alpha > 0f } })
        assertEquals("rtl", doc.hitTest(220f, 73f)?.elementId)
        assertNull(doc.hitTest(226f, 73f))
    }

    @Test
    fun mixedVerticalColumnKeepsSidewaysPunctuationAndTheNextUprightOrigin() = svgRasterTest {
        val fonts = """
            <font horiz-adv-x="1000" vert-adv-y="1000" vert-origin-x="500" vert-origin-y="800">
                <font-face font-family="Mixed" units-per-em="1000" ascent="800" descent="200"/>
                <glyph unicode="漢" d="M0 0H1000V800H0Z"/>
                <glyph unicode="!" horiz-adv-x="500" d="M0 0H200V800H0Z"/>
            </font>
        """
        val data = "x='60' y='4' writing-mode='vertical-rl' font-size='16' font-family='Mixed'"
        val actual = render("$fonts<text $data inline-size='60'>漢!漢</text>")
        // SVG 2 §11.9: this is one compound path, not three independently anchored text chunks.
        // The upright ink is 16 × 12.8; the rotated stem starts at 60 − (800 − 200) × .016 / 2.
        val expected = render("""
            <path d="M52 16.8H68V4H52Z M55.2 20V23.2H68V20Z M52 40.8H68V28H52Z"/>
        """)
        assertEquals(Color.Black, actual[60, 21])
        assertEquals(Color.Black, actual[60, 30])
        for (y in 0 until 48) for (x in 44..76) assertEquals(expected[x, y], actual[x, y], "($x,$y)")
    }

    @Test
    fun wrappedEmptyLineRetainsItsOwnLineHeight() = svgRasterTest {
        val doc = document("""
            <text id="empty" x="8" y="14" inline-size="22" style="white-space:pre-line">A&#10;<tspan
                style="line-height:28px">&#10;</tspan>A</text>
        """)
        val pixels = assertNotNull(doc.render(options)).bitmap.toPixelMap()
        // The two 12px line boxes surround a 28px blank: baselines are 40px apart.
        assertEquals(Color.Black, pixels[9, 50])
        assertEquals(Color.Transparent, pixels[9, 34])
        assertNull(doc.hitTest(9f, 34f))
        assertEquals("empty", doc.hitTest(9f, 50f)?.elementId)
    }

    @Test
    fun hardAndSoftBreaksUseBothAdjacentLineBoxes() = svgRasterTest {
        // At 1.2 line-height, a 10px em has 9px above and 3px below the baseline;
        // a 20px em has 18px above and 6px below. Upright columns split leading evenly.
        for ((writing, x, middle, last) in listOf(
            Placement("horizontal-tb", 8, "x='8' y='35'", "x='8' y='50'"),
            Placement("vertical-rl", 72, "x='54' y='14'", "x='36' y='14'"),
            Placement("vertical-lr", 16, "x='34' y='14'", "x='52' y='14'"),
        )) {
            val attributes = "x='$x' y='14' writing-mode='$writing' text-orientation='upright'"
            val reference = render("""
                <text $attributes>A<tspan $middle font-size='20'>B</tspan><tspan $last>A</tspan></text>
            """)
            for ((layout, separator) in listOf("inline-size='22'" to " ", "style='white-space:pre-line'" to "&#10;")) {
                val actual = render("""
                    <text $attributes $layout>A$separator<tspan font-size='20'>B</tspan>${separator}A</text>
                """)
                assertTrue((0..79).any { px -> (0..55).any { py -> reference[px, py].alpha > 0f } })
                for (py in 0..55) for (px in 0..79) {
                    assertEquals(reference[px, py], actual[px, py], "$writing $layout ($px, $py)")
                }
            }
        }
    }

    @Test
    fun wrappedSidewaysColumnUsesTheParagraphOriginEvenWhenTheFirstSpanIsLarger() = svgRasterTest {
        val pixels = render("""
            <text x="64" y="4" writing-mode="vertical-rl" text-orientation="sideways" inline-size="40"><tspan
                font-size="20">A</tspan>A</text>
        """)
        // The paragraph's central offset is 3px, not the first span's 6px.
        assertEquals(Color.Black, pixels[76, 7])
        assertEquals(Color.Transparent, pixels[59, 7])
        assertEquals(Color.Black, pixels[68, 26])
    }

    @Test
    fun wordWiderThanTheRemainingLineMovesWithItsFollowingSpan() = svgRasterTest {
        // 3 × 10px + a 5px space + 10px is 45px. A short overflow still forces a break.
        for ((lineHeight, spanHeight, baseline) in listOf(
            Triple("1.2", "1.2", 35), Triple("1.2", "0", 26), Triple("12px", "12px", 29),
        )) {
            val body = """AAA A <tspan font-size="20" style="line-height:$spanHeight">B</tspan>"""
            fun wrapped(width: Float) = render("""<text x="4" y="14" style="line-height:$lineHeight;inline-size:${width}px">$body</text>""")
            val actual = wrapped(44.5f)
            assertEquals(Color.Transparent, actual[40, 11], lineHeight)
            assertEquals(Color.Black, actual[5, baseline - 3], lineHeight)
            assertEquals(Color.Black, actual[20, baseline - 12], lineHeight)
            assertEquals(Color.Black, wrapped(45f)[40, 11], lineHeight)
        }
    }

    @Test
    fun rtlWordsWrapAtTheRightAnchorAndOnlyPlacedCellsReceiveEvents() = svgRasterTest {
        val doc = document("""
            <text id="rtl" x="62" y="14" direction="rtl" inline-size="21" style="line-height:28px">אב אב</text>
            <text id="positioned" x="10 50" y="72" dx="0 6">AA</text>
            <text id="clipped" x="82" y="14" inline-size="6" style="white-space:nowrap;text-overflow:clip">AA</text>
            <text id="rotated" x="100" y="52" rotate="45">A</text>
        """)
        val pixels = assertNotNull(doc.render(options)).bitmap.toPixelMap()
        for (baseline in listOf(14, 42)) {
            // Bet is the short left glyph; alef is the tall right glyph.
            assertEquals(Color.Black, pixels[44, baseline - 2])
            assertEquals(Color.Transparent, pixels[44, baseline - 6])
            assertEquals(Color.Black, pixels[54, baseline - 6])
            assertEquals("rtl", doc.hitTest(59f, baseline - 4f)?.elementId)
        }
        assertNull(doc.hitTest(48f, 25f))
        assertEquals("positioned", doc.hitTest(18f, 68f)?.elementId) // inside the advance but outside the painted stem
        assertNull(doc.hitTest(34f, 68f))
        assertEquals("positioned", doc.hitTest(58f, 68f)?.elementId)
        assertEquals("clipped", doc.hitTest(84f, 10f)?.elementId)
        assertNull(doc.hitTest(90f, 10f))
        assertEquals("rotated", doc.hitTest(106f, 52f)?.elementId)
        assertNull(doc.hitTest(99f, 47f))
    }

    @Test
    fun supplementaryCharactersConsumeOneAbsolutePositionAndTrackingLeavesAGap() = svgRasterTest {
        val doc = document("""
            <text id="positions" x="8 42 76" y="15">A&#x20000;A</text>
            <text id="tracking" x="8" y="46" letter-spacing="28">AA</text>
        """)
        val pixels = assertNotNull(doc.render(options)).bitmap.toPixelMap()
        for (x in listOf(9, 43, 77)) assertEquals(Color.Black, pixels[x, 11])
        assertEquals(Color.Black, pixels[47, 42])
        assertNull(doc.hitTest(28f, 42f))
        assertEquals("tracking", doc.hitTest(53f, 42f)?.elementId)
    }

    private data class Placement(val mode: String, val x: Int, val middle: String, val last: String)

    @Test
    fun objectBoundingBoxClipsUseFullTransformedCellsIncludingSpaces() = svgRasterTest {
        val doc = document("""
            <clipPath id="left" clipPathUnits="objectBoundingBox"><rect width=".5" height="1"/></clipPath>
            <clipPath id="top" clipPathUnits="objectBoundingBox"><rect width="1" height=".5"/></clipPath>
            <text id="stem" x="10" y="14" clip-path="url(#left)">A</text>
            <text id="space" x="10" y="44" style="white-space:pre" clip-path="url(#left)">A </text>
            <text id="em" x="35" y="14" clip-path="url(#top)">A</text>
            <text id="scaled" x="60" y="8" rotate="90" textLength="20" lengthAdjust="spacingAndGlyphs" clip-path="url(#top)">A</text>
            <text id="upright" x="100" y="8" writing-mode="vertical-rl" text-orientation="upright" clip-path="url(#left)">A</text>
            <text id="side" x="120" y="8" writing-mode="sideways-rl" clip-path="url(#top)">A</text>
            <text id="diagonal" x="150" y="16" rotate="45" pointer-events="bounding-box">A</text>
            <text id="tall" x="170" y="12" writing-mode="vertical-rl" text-orientation="upright" clip-path="url(#top)">V</text>
        """)
        val pixels = assertNotNull(doc.render(options)).bitmap.toPixelMap()
        // The 4px stem is entirely inside half the 10px advance, and the em spans y=6..16.
        assertEquals(Color.Black, pixels[13, 10])
        assertEquals("stem", doc.hitTest(13f, 10f)?.elementId)
        assertEquals("stem", doc.hitTest(14.5f, 10f)?.elementId)
        assertNull(doc.hitTest(16f, 10f))
        assertEquals("space", doc.hitTest(17f, 40f)?.elementId)
        assertNull(doc.hitTest(18f, 40f))
        assertEquals("em", doc.hitTest(36f, 10.5f)?.elementId)
        assertNull(doc.hitTest(36f, 11.5f))
        assertEquals("scaled", doc.hitTest(65f, 17.5f)?.elementId)
        assertNull(doc.hitTest(65f, 19f))
        assertEquals("upright", doc.hitTest(99.5f, 12f)?.elementId)
        assertNull(doc.hitTest(101f, 12f))
        assertEquals("side", doc.hitTest(124f, 12.5f)?.elementId)
        assertNull(doc.hitTest(124f, 14f))
        // A corner of the axis-aligned bounding box lies outside the rotated cell itself.
        assertEquals("diagonal", doc.hitTest(149f, 11f)?.elementId)
        assertNull(doc.hitTest(148f, 11f))
        // Width is one em, not the 3px horizontal advance. Height is the 15px vertical advance.
        assertEquals("tall", doc.hitTest(174f, 19f)?.elementId)
        assertNull(doc.hitTest(174f, 20f))
    }

    @Test
    fun nativeSpacesHaveAClipReferenceBoxWithoutInk() = svgRasterTest {
        val doc = document("""
            <clipPath id="half" clipPathUnits="objectBoundingBox"><rect width=".5" height="1"/></clipPath>
            <text id="spaces" x="80" y="32" text-anchor="middle" font-family="sans-serif" font-size="20"
                style="white-space:pre" clip-path="url(#half)">&#32;&#32;&#32;&#32;</text>
        """)
        // Center anchoring makes the clipping edge independent of the native space advance.
        assertEquals("spaces", doc.hitTest(79f, 28f)?.elementId)
        assertNull(doc.hitTest(81f, 28f))
    }

    @Test
    fun hitUsesTheInnermostTextOwnerAndOnlyItsLinkEvenThroughUse() = svgRasterTest {
        val doc = document("""
            <text id="label" y="14" pointer-events="none"><a href="#wrong"><tspan x="10">A</tspan></a><a
                id="link" href="#right" pointer-events="all"><tspan id="second" x="50">A</tspan></a></text>
            <use id="copy" x="90" href="#label"/>
        """)
        assertNull(doc.hitTest(18f, 10f))
        val hit = assertNotNull(doc.hitTest(58f, 10f))
        assertEquals("second", hit.elementId)
        assertEquals(listOf("second", "link", "label"), hit.elementIds)
        assertEquals("#right", hit.href)
        assertNull(doc.hitTest(108f, 10f))
        val copy = assertNotNull(doc.hitTest(148f, 10f))
        assertEquals("copy", copy.elementId)
        assertEquals(listOf("copy"), copy.elementIds)
        assertEquals("#right", copy.href)
    }

    @Test
    fun preservedBreaksIncludeTheRootStrutWithAndWithoutInlineSize() = svgRasterTest {
        val small = "font-size='10' style='line-height:10px'"
        for (mode in listOf("pre", "pre-line")) for (width in listOf("", "inline-size='160'")) {
            val pixels = render("""
                <text x="10" y="14" $width font-size="20" style="white-space:$mode;line-height:40px"><tspan
                    $small>A</tspan>&#10;<tspan $small>A</tspan></text>
                <text x="40" y="14" $width font-size="20" style="white-space:$mode;line-height:30px"><tspan
                    $small>A&#10;&#10;A</tspan></text>
            """)
            assertEquals(Color.Black, pixels[11, 10])
            assertEquals(Color.Transparent, pixels[11, 20])
            assertEquals(Color.Black, pixels[11, 50])
            assertEquals(Color.Black, pixels[41, 70])
        }
    }

    @Test
    fun shiftedZeroHeightSpanStillContributesItsOffsetToTheLineBox() = svgRasterTest {
        // Root strut: 9px above and 3px below. A 10px shift puts the zero-height
        // inline at 13px above the baseline, so the next baseline is 14 + 3 + 13.
        for ((layout, separator) in listOf("" to "&#10;", "inline-size='80'" to "&#10;", "inline-size='10'" to " ")) {
            val pixels = render("""
                <text x="10" y="14" $layout style="white-space:pre-line">A$separator<tspan
                    style="line-height:0;baseline-shift:10px" fill="blue">A</tspan></text>
            """)
            assertEquals(Color.Black, pixels[11, 10])
            assertEquals(Color.Blue, pixels[11, 19])
        }
    }

    @Test
    fun overlappingGlyphsApplyFillAlphaOncePerAnchoredChunk() = svgRasterTest {
        val font = kotlin.io.encoding.Base64.decode(squarePeriodFont)
        val doc = document("""
            <g font-family="Squares" font-size="20" fill-opacity=".5">
                <text x="4" y="20" dx="0 -20">..</text>
                <text x="32" y="20" dx="0 -16" dy="0 4" fill="#00000080" fill-opacity="1">..</text>
                <text x="60 60" y="20">..</text>
                <text x="88" y="20"><tspan opacity=".5" dx="0 -20">..</tspan></text>
                <text x="116" y="20" font-family="CellFixture" dx="0 -20">AA</text>
                <text x="144 144" y="20" font-family="CellFixture">AA</text>
                <text x="172" y="20"><tspan>.</tspan><tspan dx="-20">.</tspan></text>
                <text x="200" y="20" font-family="CellFixture" fill-rule="evenodd" dx="0 -20">AA</text>
                <text x="60" y="52">.</text><text x="60" y="52">.</text>
                <g font-family="CellFixture"><text x="144" y="52">A</text><text x="144" y="52">A</text></g>
            </g>
        """)
        val pixels = doc.renderResult(SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { family, _, _ -> font.takeIf { family == "Squares" } }
        }).getOrThrow().bitmap.toPixelMap()
        // dx/dy move glyphs within a chunk. A second absolute x starts another fill.
        assertEquals(128f / 255f, pixels[14, 10].alpha)
        assertEquals(128f / 255f, pixels[44, 14].alpha)
        // Two anchored chunks must composite exactly like two independent text elements.
        // Compare with the same rasterizer rather than imposing an intermediate rounding rule.
        assertTrue(pixels[70, 42].alpha > pixels[14, 10].alpha)
        assertEquals(pixels[70, 42], pixels[70, 10])
        assertEquals(64f / 255f, pixels[98, 10].alpha)
        assertEquals(128f / 255f, pixels[120, 10].alpha)
        assertTrue(pixels[148, 42].alpha > pixels[120, 10].alpha)
        assertEquals(pixels[148, 42], pixels[148, 10])
        assertEquals(128f / 255f, pixels[182, 10].alpha)
        assertEquals(128f / 255f, pixels[204, 10].alpha)
    }

    @Test
    fun enclosingInlineBoxesContributeOnEveryLineAndColumn() = svgRasterTest {
        val leaf = "<tspan style='line-height:10px'>A</tspan>"
        for ((layout, separator) in listOf(
            "style='white-space:pre;line-height:10px'" to "&#10;",
            "style='white-space:pre-line;line-height:10px' inline-size='60'" to "&#10;",
            "style='line-height:10px' inline-size='10'" to " ",
        )) {
            val content = "<tspan style='line-height:40px'>$leaf$separator$leaf</tspan>"
            val pixels = render("""
                <text x="12" y="12" $layout>$content</text>
                <text x="120" y="12" $layout writing-mode="vertical-rl" text-orientation="upright">$content</text>
                <text x="160" y="12" $layout writing-mode="vertical-lr" text-orientation="upright">$content</text>
            """)
            assertEquals(Color.Black, pixels[13, 8])
            assertEquals(Color.Transparent, pixels[13, 18])
            assertEquals(Color.Black, pixels[13, 48])
            assertEquals(Color.Black, pixels[117, 15])
            assertEquals(Color.Black, pixels[77, 15])
            assertEquals(Color.Black, pixels[157, 15])
            assertEquals(Color.Black, pixels[197, 15])
        }
        for (width in listOf("", "inline-size='60'")) {
            val pixels = render("""
                <text x="12" y="12" $width style="white-space:pre;line-height:10px"><tspan style="line-height:30px"><tspan
                    style="line-height:10px">A&#10;&#10;A</tspan></tspan></text>
            """)
            assertEquals(Color.Transparent, pixels[13, 38])
            assertEquals(Color.Black, pixels[13, 68])
        }
    }

    @Test
    fun ellipsingKeepsTheOriginalCharacterLinksAndPointerRules() = svgRasterTest {
        val doc = document("""
            <text id="label" x="4" y="10" font-size="6" font-family="sans-serif" inline-size="10"
                style="white-space:nowrap;text-overflow:ellipsis"><a id="link" href="#go">HHHHH</a></text>
            <text id="more" x="4" y="34" font-size="6" inline-size="14" style="white-space:nowrap;text-overflow:ellipsis">A<a
                href="#hidden" pointer-events="none">A</a><a href="#third">AAA</a></text>
        """)
        val hit = assertNotNull(doc.hitTest(10f, 9f))
        assertEquals(listOf("link", "label"), hit.elementIds)
        assertEquals("#go", hit.href)
        assertNull(doc.hitTest(15f, 9f))
        // The next two elided cells start at 10 and 16. The inline clip ends at 18.
        assertNull(doc.hitTest(12f, 33f))
        assertEquals("#third", doc.hitTest(17f, 33f)?.href)
        assertNull(doc.hitTest(19f, 33f))
        val rendered = assertNotNull(doc.render(options))
        assertNull(rendered.hitTest(12f, 33f))
        assertEquals("#third", rendered.hitTest(17f, 33f)?.href)
        assertNull(rendered.hitTest(19f, 33f))
    }

    @Test
    fun preservedBreakContributesToTheLastLineOfItsInline() = svgRasterTest {
        val pixels = render("""
            <text x="10" y="14" style="white-space:pre;line-height:10px">A<tspan style="line-height:40px">&#10;A</tspan></text>
            <text x="40" y="14" inline-size="12" style="white-space:pre-line;line-height:10px">A A<tspan style="line-height:40px">&#10;A</tspan></text>
        """)
        // The break adds 17px below the first baseline, and the next line needs 23px above it.
        assertEquals(Color.Black, pixels[11, 50])
        assertEquals(Color.Transparent, pixels[11, 35])
        // The forced break closes the second soft line, not the first: baselines 14, 39, 79.
        assertEquals(Color.Black, pixels[41, 35])
        assertEquals(Color.Black, pixels[41, 75])
    }

    @Test
    fun linksClipInLocalTextCoordinatesWithoutClippingMeasurement() = svgRasterTest {
        val doc = document("""
            <a href="#outer"><g transform="translate(30 0)"><text id="label" x="4" y="14" inline-size="6"
                style="white-space:nowrap;text-overflow:clip">AA</text></g></a>
            <textArea x="80" y="30" width="24" height="5" line-increment="5"><a href="#area">A</a></textArea>
        """)
        val rendered = assertNotNull(doc.render(options))
        assertEquals(SvgRect(34f, 6f, 20f, 10f), doc.measureElementBounds("label"))
        assertEquals("#outer", rendered.hitTest(39f, 10f)?.href)
        assertNull(rendered.hitTest(41f, 10f))
        assertEquals("#area", rendered.hitTest(81f, 32f)?.href)
        assertNull(rendered.hitTest(81f, 28f))
    }

    @Test
    fun boundingBoxTargetsTheInnermostOwnerAcrossChunksAndDescendants() = svgRasterTest {
        val doc = document("""
            <text id="label" y="14" pointer-events="bounding-box"><a href="#go"><tspan id="span" x="10 50">AA</tspan></a></text>
            <text y="40"><a href="#group" id="group" pointer-events="bounding-box"><tspan x="10">A</tspan><tspan x="50">A</tspan></a></text>
            <text y="70"><a href="#ordinary"><tspan x="10" dx="0 30">AA</tspan></a></text>
        """)
        val rendered = assertNotNull(doc.render(options))
        assertEquals(SvgRect(10f, 6f, 50f, 10f), doc.measureElementBounds("span"))
        assertEquals("span", doc.hitTest(34f, 10f)?.elementId)
        assertEquals("#go", doc.hitTest(34f, 10f)?.href)
        assertEquals("#go", rendered.hitTest(34f, 10f)?.href)
        assertEquals("group", doc.hitTest(34f, 36f)?.elementId)
        assertEquals("#group", rendered.hitTest(34f, 36f)?.href)
        assertNull(doc.hitTest(34f, 66f))
        assertNull(rendered.hitTest(34f, 66f))
    }

    @Test
    fun zeroAdvanceContributesGeometryButNoPointerArea() = svgRasterTest {
        val doc = document("""
            <text id="mixed" y="14"><a id="link" href="#mixed"><tspan x="10 50">AZ</tspan></a></text>
            <text y="40"><a id="zero" href="#zero"><tspan x="30">Z</tspan></a></text>
            <text x="70" y="40" rotate="45"><a id="tilted" href="#tilted">Z</a></text>
        """)
        val rendered = assertNotNull(doc.render(options))
        assertEquals(SvgRect(10f, 6f, 40f, 10f), doc.measureElementBounds("mixed"))
        assertEquals(SvgRect(10f, 6f, 40f, 10f), doc.measureElementBounds("link"))
        assertEquals(SvgRect(30f, 32f, 0f, 10f), doc.measureElementBounds("zero"))
        val tilted = assertNotNull(doc.measureElementBounds("tilted"))
        assertTrue(tilted.width > 7f && tilted.height > 7f)
        assertNull(doc.hitTest(50f, 10f))
        assertNull(rendered.hitTest(50f, 10f))
        assertNull(doc.hitTest(70f, 40f))
        assertNull(rendered.hitTest(70f, 40f))
    }

    @Test
    fun baselineShiftPercentagesResolveAgainstLineHeightInsideMath() = svgRasterTest {
        val doc = document("""
            <text y="30" style="line-height:20px"><tspan x="10" id="calc" baseline-shift="calc(5px + 25%)">A</tspan><tspan
                x="40" id="animated">A<animate attributeName="baseline-shift" from="10px" to="50%" dur="2s"/></tspan></text>
        """)
        val halfway = SvgRenderOptions { sampleTimeMillis = 1000L }
        assertEquals(SvgRect(10f, 12f, 10f, 10f), doc.measureElementBounds("calc", halfway))
        assertEquals(SvgRect(40f, 12f, 10f, 10f), doc.measureElementBounds("animated", halfway))
    }

    @Test
    fun groupClipMapsCellCornersBeforeComputingItsReferenceBox() = svgRasterTest {
        val doc = document("""
            <clipPath id="quarter" clipPathUnits="objectBoundingBox"><rect width=".25" height="1"/></clipPath>
            <g clip-path="url(#quarter)">
                <text id="unrotated" x="40" y="14" rotate="45" transform="rotate(-45 40 14)">A</text>
            </g>
        """)
        // The rotations cancel: the resulting 10px cell is clipped at 42.5.
        val pixels = assertNotNull(doc.render(options)).bitmap.toPixelMap()
        assertEquals(Color.Black, pixels[41, 10])
        assertEquals(Color.Transparent, pixels[43, 10])
        assertEquals("unrotated", doc.hitTest(42f, 10f)?.elementId)
        assertNull(doc.hitTest(43f, 10f))
    }

    private val options = SvgRenderOptions { maxRasterScale = 1f }
    private fun render(content: String) = assertNotNull(document(content).render(options)).bitmap.toPixelMap()

    private fun document(content: String) = assertNotNull(parseSvgDocument("""
        <svg xmlns="http://www.w3.org/2000/svg" width="240" height="88" font-family="CellFixture" font-size="10" style="line-height:1.2">
            <defs><font horiz-adv-x="1000" vert-adv-y="1000" vert-origin-x="500" vert-origin-y="800">
                <font-face font-family="CellFixture" units-per-em="1000" ascent="800" descent="200"/>
                <glyph unicode="A" d="M0 0H400V800H0Z"/>
                <glyph unicode="Z" horiz-adv-x="0" d="M0 0H400V800H0Z"/>
                <glyph unicode="V" horiz-adv-x="300" vert-adv-y="1500"><rect width="300" height="800"/></glyph>
                <glyph unicode="B" d="M0 0H400V800H0Z"/>
                <glyph unicode="א" d="M0 0H400V800H0Z"/>
                <glyph unicode="ב" d="M0 0H600V400H0Z"/>
                <glyph unicode="&#x20000;" d="M0 0H400V800H0Z"/>
                <glyph unicode=" " horiz-adv-x="500"/>
            </font></defs>
            $content
        </svg>
    """.trimIndent()))
}
