package io.github.yukonga.kanvassvg

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.graphics.asAndroidBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SvgTextPlacementDeviceTest {
    @Test
    fun wholeRunsMatchNativeShapingForLatinCombiningMarksAndRtl() {
        for ((label, rtl) in listOf("AVATAR 123" to false, "Cafe\u0301 facile" to false, "مرحبا بالعالم" to true)) {
            val align = if (rtl) "direction='rtl' text-anchor='end'" else ""
            val actual = render("""
                <text x="8" y="32" font-family="sans-serif" font-size="20" fill="blue" $align>$label</text>
            """)
            val expected = Bitmap.createBitmap(actual.width, actual.height, Bitmap.Config.ARGB_8888)
            val font = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                typeface = Typeface.create(Typeface.SANS_SERIF, 400, false)
                textSize = 20f
                color = Color.BLUE
            }
            Canvas(expected).drawTextRun(label.toCharArray(), 0, label.length, 0, label.length, 8f, 32f, rtl, font)
            assertTrue((8 until expected.width).any { x -> (8..40).any { y -> Color.alpha(expected.getPixel(x, y)) > 0 } })
            assertTrue("native run: $label", expected.sameAs(actual))
        }
    }

    @Test
    fun repeatedBidiRunsKeepTheirOwnInkAnchorsAndCells() {
        val font = "font-family='sans-serif' font-size='18'"
        val suffix = "سلام &#x1f469;&#x200d;&#x1f680;"
        val first = "<text $font x='10' y='28' fill='red'><a href='#one'>A $suffix</a></text>"
        val second = "<text $font x='230' y='70' text-anchor='end' fill='blue'><a href='#two'>Cafe&#x301; $suffix</a></text>"
        val combined = requireNotNull(document(first + second).render(options))
        val pixels = combined.bitmap.asAndroidBitmap()
        val upper = render(first)
        val lower = render(second)
        for (y in 0 until pixels.height) {
            val expected = if (y < 44) upper else lower
            for (x in 0 until pixels.width) assertEquals(expected.getPixel(x, y), pixels.getPixel(x, y))
        }
        assertEquals("#one", combined.hitTest(12f, 24f)?.href)
        assertEquals("#two", combined.hitTest(228f, 66f)?.href)
        assertNull(combined.hitTest(12f, 66f))
    }

    @Test
    fun distinctEqualHashRunsKeepTheirOwnOutlines() {
        val font = "font-family='sans-serif' font-size='20' text-decoration='underline'"
        val first = "<text $font x='10' y='28'>Aa</text>"
        val second = "<text $font x='10' y='68'>BB</text>"
        val combined = render(first + second)
        val expected = render(second)
        for (y in 44 until combined.height) for (x in 0 until combined.width) {
            assertEquals(expected.getPixel(x, y), combined.getPixel(x, y))
        }
    }

    @Test
    fun nestedOpacityDoesNotLeakBetweenPlainRuns() {
        val pixels = render("""
            <g font-family="sans-serif" font-size="20" fill="red">
                <text x="8" y="28"><tspan opacity=".5">Repeated 123</tspan></text>
                <text x="8" y="68">Repeated 123</text>
            </g>
        """)
        var opaque = false
        for (y in 0 until 40) for (x in 0 until pixels.width) {
            val original = pixels.getPixel(x, y + 40)
            val faded = pixels.getPixel(x, y)
            if (original == Color.RED) opaque = true
            assertEquals(Color.alpha(original) * .5f, Color.alpha(faded).toFloat(), 1f)
        }
        assertTrue(opaque)
    }

    @Test
    fun positionedCellsExcludeTrackingInterlineAndOverflowGaps() {
        val doc = document("""
            <text id="positions" x="10 50 90" y="14" dx="0 6 0">A&#x20000;A</text>
            <text id="lines" x="10" y="42" inline-size="10" style="line-height:28px">A A</text>
            <text id="tracking" x="50" y="42" letter-spacing="24">AA</text>
            <text id="clip" x="110" y="14" inline-size="6" style="white-space:nowrap;text-overflow:clip">AA</text>
        """)
        val bitmap = requireNotNull(doc.render(options)).bitmap.asAndroidBitmap()
        for (x in listOf(11, 57, 91)) assertEquals(Color.BLACK, bitmap.getPixel(x, 10))
        assertEquals("positions", doc.hitTest(18f, 10f)?.elementId)
        assertNull(doc.hitTest(34f, 10f))
        assertEquals("positions", doc.hitTest(59f, 10f)?.elementId)
        assertNull(doc.hitTest(14f, 52f))
        assertEquals("lines", doc.hitTest(14f, 66f)?.elementId)
        assertNull(doc.hitTest(70f, 38f))
        assertEquals("tracking", doc.hitTest(85f, 38f)?.elementId)
        assertEquals("clip", doc.hitTest(114f, 10f)?.elementId)
        assertNull(doc.hitTest(118f, 10f))
    }

    @Test
    fun sidewaysAndMixedColumnsUseTheDocumentFontsCentralBaseline() {
        val pixels = render("""
            <text x="64" y="4" writing-mode="vertical-rl" text-orientation="sideways" inline-size="40"><tspan
                font-size="20">A</tspan>A</text>
            <text x="110" y="4" writing-mode="vertical-rl" text-orientation="mixed">A</text>
        """)
        // The wrapped column keeps its 3px paragraph offset even for the 20px first span.
        assertEquals(Color.BLACK, pixels.getPixel(76, 7))
        assertEquals(Color.TRANSPARENT, pixels.getPixel(59, 7))
        assertEquals(Color.BLACK, pixels.getPixel(68, 26))
        assertEquals(Color.BLACK, pixels.getPixel(107, 6))
        assertEquals(Color.TRANSPARENT, pixels.getPixel(106, 6))
    }

    @Test
    fun hardAndSoftBreaksMeasureTheAdjacentSpansInBothAxes() {
        for (mode in listOf("horizontal-tb", "vertical-rl", "vertical-lr")) {
            val x = if (mode == "vertical-rl") 80 else 10
            val setup = "x='$x' y='14' writing-mode='$mode' text-orientation='upright'"
            val middle = when (mode) {
                "vertical-rl" -> "x='62' y='14'"
                "vertical-lr" -> "x='28' y='14'"
                else -> "x='10' y='35'"
            }
            val last = when (mode) {
                "vertical-rl" -> "x='44' y='14'"
                "vertical-lr" -> "x='46' y='14'"
                else -> "x='10' y='50'"
            }
            val expected = render("<text $setup>A<tspan $middle font-size='20'>A</tspan><tspan $last>A</tspan></text>")
            assertTrue((0..90).any { px -> (0..54).any { py -> expected.getPixel(px, py) == Color.BLACK } })
            for ((layout, separator) in listOf("inline-size='22'" to " ", "style='white-space:pre-line'" to "&#10;")) {
                val actual = render("<text $setup $layout>A$separator<tspan font-size='20'>A</tspan>${separator}A</text>")
                assertTrue("$mode $layout", expected.sameAs(actual))
            }
        }
    }

    @Test
    fun objectBoundingBoxClipsUseFullTransformedCellsIncludingSpaces() {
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
        val pixels = requireNotNull(doc.render(options)).bitmap.asAndroidBitmap()
        // The 4px stem is entirely inside half the 10px advance, and the em spans y=6..16.
        assertEquals(Color.BLACK, pixels.getPixel(13, 10))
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
    fun nativeSpacesHaveAClipReferenceBoxWithoutInk() {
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
    fun hitUsesTheInnermostTextOwnerAndOnlyItsLinkEvenThroughUse() {
        val doc = document("""
            <text id="label" y="14" pointer-events="none"><a href="#wrong"><tspan x="10">A</tspan></a><a
                id="link" href="#right" pointer-events="all"><tspan id="second" x="50">A</tspan></a></text>
            <use id="copy" x="90" href="#label"/>
        """)
        assertNull(doc.hitTest(18f, 10f))
        val hit = requireNotNull(doc.hitTest(58f, 10f))
        assertEquals("second", hit.elementId)
        assertEquals(listOf("second", "link", "label"), hit.elementIds)
        assertEquals("#right", hit.href)
        assertNull(doc.hitTest(108f, 10f))
        val copy = requireNotNull(doc.hitTest(148f, 10f))
        assertEquals("copy", copy.elementId)
        assertEquals(listOf("copy"), copy.elementIds)
        assertEquals("#right", copy.href)
    }

    @Test
    fun preservedBreaksIncludeTheRootStrutWithAndWithoutInlineSize() {
        val small = "font-size='10' style='line-height:10px'"
        for (mode in listOf("pre", "pre-line")) for (width in listOf("", "inline-size='160'")) {
            val pixels = render("""
                <text x="10" y="14" $width font-size="20" style="white-space:$mode;line-height:40px"><tspan
                    $small>A</tspan>&#10;<tspan $small>A</tspan></text>
                <text x="40" y="14" $width font-size="20" style="white-space:$mode;line-height:30px"><tspan
                    $small>A&#10;&#10;A</tspan></text>
            """)
            assertEquals(Color.BLACK, pixels.getPixel(11, 10))
            assertEquals(Color.TRANSPARENT, pixels.getPixel(11, 20))
            assertEquals(Color.BLACK, pixels.getPixel(11, 50))
            assertEquals(Color.BLACK, pixels.getPixel(41, 70))
        }
    }

    @Test
    fun shiftedZeroHeightSpanStillContributesItsOffsetToTheLineBox() {
        // Root strut: 9px above and 3px below. A 10px shift puts the zero-height
        // inline at 13px above the baseline, so the next baseline is 14 + 3 + 13.
        for ((layout, separator) in listOf("" to "&#10;", "inline-size='80'" to "&#10;", "inline-size='10'" to " ")) {
            val pixels = render("""
                <text x="10" y="14" $layout style="white-space:pre-line">A$separator<tspan
                    style="line-height:0;baseline-shift:10px" fill="blue">A</tspan></text>
            """)
            assertEquals(Color.BLACK, pixels.getPixel(11, 10))
            assertEquals(Color.BLUE, pixels.getPixel(11, 19))
        }
    }

    @Test
    fun overlappingGlyphsApplyFillAlphaOncePerAnchoredChunk() {
        val font = android.util.Base64.decode(ANDROID_SQUARE_PERIOD_FONT, android.util.Base64.DEFAULT)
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
            </g>
        """)
        val pixels = doc.renderResult(SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { family, _, _ -> font.takeIf { family == "Squares" } }
        }).getOrThrow().bitmap.asAndroidBitmap()
        // dx/dy move glyphs within a chunk. A second absolute x starts another fill.
        assertEquals(128, Color.alpha(pixels.getPixel(14, 10)))
        assertEquals(128, Color.alpha(pixels.getPixel(44, 14)))
        assertEquals(192, Color.alpha(pixels.getPixel(70, 10)))
        assertEquals(64, Color.alpha(pixels.getPixel(98, 10)))
        assertEquals(128, Color.alpha(pixels.getPixel(120, 10)))
        assertEquals(192, Color.alpha(pixels.getPixel(148, 10)))
        assertEquals(128, Color.alpha(pixels.getPixel(182, 10)))
        assertEquals(128, Color.alpha(pixels.getPixel(204, 10)))
    }

    @Test
    fun enclosingInlineBoxesContributeOnEveryLineAndColumn() {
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
            assertEquals(Color.BLACK, pixels.getPixel(13, 8))
            assertEquals(Color.TRANSPARENT, pixels.getPixel(13, 18))
            assertEquals(Color.BLACK, pixels.getPixel(13, 48))
            assertEquals(Color.BLACK, pixels.getPixel(117, 15))
            assertEquals(Color.BLACK, pixels.getPixel(77, 15))
            assertEquals(Color.BLACK, pixels.getPixel(157, 15))
            assertEquals(Color.BLACK, pixels.getPixel(197, 15))
        }
        for (width in listOf("", "inline-size='60'")) {
            val pixels = render("""
                <text x="12" y="12" $width style="white-space:pre;line-height:10px"><tspan style="line-height:30px"><tspan
                    style="line-height:10px">A&#10;&#10;A</tspan></tspan></text>
            """)
            assertEquals(Color.TRANSPARENT, pixels.getPixel(13, 38))
            assertEquals(Color.BLACK, pixels.getPixel(13, 68))
        }
    }

    @Test
    fun ellipsingKeepsTheOriginalCharacterLinksAndPointerRules() {
        val doc = document("""
            <text id="label" x="4" y="10" font-size="6" font-family="sans-serif" inline-size="10"
                style="white-space:nowrap;text-overflow:ellipsis"><a id="link" href="#go">HHHHH</a></text>
            <text id="more" x="4" y="34" font-size="6" inline-size="14" style="white-space:nowrap;text-overflow:ellipsis">A<a
                href="#hidden" pointer-events="none">A</a><a href="#third">AAA</a></text>
        """)
        val hit = requireNotNull(doc.hitTest(10f, 9f))
        assertEquals(listOf("link", "label"), hit.elementIds)
        assertEquals("#go", hit.href)
        assertNull(doc.hitTest(15f, 9f))
        // The next two elided cells start at 10 and 16. The inline clip ends at 18.
        assertNull(doc.hitTest(12f, 33f))
        assertEquals("#third", doc.hitTest(17f, 33f)?.href)
        assertNull(doc.hitTest(19f, 33f))
        val rendered = requireNotNull(doc.render(options))
        assertNull(rendered.hitTest(12f, 33f))
        assertEquals("#third", rendered.hitTest(17f, 33f)?.href)
        assertNull(rendered.hitTest(19f, 33f))
    }

    @Test
    fun preservedBreakContributesToTheLastLineOfItsInline() {
        val pixels = render("""
            <text x="10" y="14" style="white-space:pre;line-height:10px">A<tspan style="line-height:40px">&#10;A</tspan></text>
            <text x="40" y="14" inline-size="12" style="white-space:pre-line;line-height:10px">A A<tspan style="line-height:40px">&#10;A</tspan></text>
        """)
        // The break adds 17px below the first baseline, and the next line needs 23px above it.
        assertEquals(Color.BLACK, pixels.getPixel(11, 50))
        assertEquals(Color.TRANSPARENT, pixels.getPixel(11, 35))
        // The forced break closes the second soft line, not the first: baselines 14, 39, 79.
        assertEquals(Color.BLACK, pixels.getPixel(41, 35))
        assertEquals(Color.BLACK, pixels.getPixel(41, 75))
    }

    @Test
    fun linksClipInLocalTextCoordinatesWithoutClippingMeasurement() {
        val doc = document("""
            <a href="#outer"><g transform="translate(30 0)"><text id="label" x="4" y="14" inline-size="6"
                style="white-space:nowrap;text-overflow:clip">AA</text></g></a>
            <textArea x="80" y="30" width="24" height="5" line-increment="5"><a href="#area">A</a></textArea>
        """)
        val rendered = requireNotNull(doc.render(options))
        assertEquals(SvgRect(34f, 6f, 20f, 10f), doc.measureElementBounds("label"))
        assertEquals("#outer", rendered.hitTest(39f, 10f)?.href)
        assertNull(rendered.hitTest(41f, 10f))
        assertEquals("#area", rendered.hitTest(81f, 32f)?.href)
        assertNull(rendered.hitTest(81f, 28f))
    }

    @Test
    fun boundingBoxTargetsTheInnermostOwnerAcrossChunksAndDescendants() {
        val doc = document("""
            <text id="label" y="14" pointer-events="bounding-box"><a href="#go"><tspan id="span" x="10 50">AA</tspan></a></text>
            <text y="40"><a href="#group" id="group" pointer-events="bounding-box"><tspan x="10">A</tspan><tspan x="50">A</tspan></a></text>
            <text y="70"><a href="#ordinary"><tspan x="10" dx="0 30">AA</tspan></a></text>
        """)
        val rendered = requireNotNull(doc.render(options))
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
    fun zeroAdvanceContributesGeometryButNoPointerArea() {
        val doc = document("""
            <text id="mixed" y="14"><a id="link" href="#mixed"><tspan x="10 50">AZ</tspan></a></text>
            <text y="40"><a id="zero" href="#zero"><tspan x="30">Z</tspan></a></text>
            <text x="70" y="40" rotate="45"><a id="tilted" href="#tilted">Z</a></text>
        """)
        val rendered = requireNotNull(doc.render(options))
        assertEquals(SvgRect(10f, 6f, 40f, 10f), doc.measureElementBounds("mixed"))
        assertEquals(SvgRect(10f, 6f, 40f, 10f), doc.measureElementBounds("link"))
        assertEquals(SvgRect(30f, 32f, 0f, 10f), doc.measureElementBounds("zero"))
        val tilted = requireNotNull(doc.measureElementBounds("tilted"))
        assertTrue(tilted.width > 7f && tilted.height > 7f)
        assertNull(doc.hitTest(50f, 10f))
        assertNull(rendered.hitTest(50f, 10f))
        assertNull(doc.hitTest(70f, 40f))
        assertNull(rendered.hitTest(70f, 40f))
    }

    @Test
    fun baselineShiftPercentagesResolveAgainstLineHeightInsideMath() {
        val doc = document("""
            <text y="30" style="line-height:20px"><tspan x="10" id="calc" baseline-shift="calc(5px + 25%)">A</tspan><tspan
                x="40" id="animated">A<animate attributeName="baseline-shift" from="10px" to="50%" dur="2s"/></tspan></text>
        """)
        val halfway = SvgRenderOptions { sampleTimeMillis = 1000L }
        assertEquals(SvgRect(10f, 12f, 10f, 10f), doc.measureElementBounds("calc", halfway))
        assertEquals(SvgRect(40f, 12f, 10f, 10f), doc.measureElementBounds("animated", halfway))
    }

    @Test
    fun groupClipMapsCellCornersBeforeComputingItsReferenceBox() {
        val doc = document("""
            <clipPath id="quarter" clipPathUnits="objectBoundingBox"><rect width=".25" height="1"/></clipPath>
            <g clip-path="url(#quarter)">
                <text id="unrotated" x="40" y="14" rotate="45" transform="rotate(-45 40 14)">A</text>
            </g>
        """)
        // The rotations cancel: the resulting 10px cell is clipped at 42.5.
        val pixels = requireNotNull(doc.render(options)).bitmap.asAndroidBitmap()
        assertEquals(Color.BLACK, pixels.getPixel(41, 10))
        assertEquals(Color.TRANSPARENT, pixels.getPixel(43, 10))
        assertEquals("unrotated", doc.hitTest(42f, 10f)?.elementId)
        assertNull(doc.hitTest(43f, 10f))
    }

    private val options = SvgRenderOptions { maxRasterScale = 1f }
    private fun render(content: String) = requireNotNull(document(content).render(options)).bitmap.asAndroidBitmap()

    private fun document(content: String) = requireNotNull(parseSvgDocument("""
        <svg xmlns="http://www.w3.org/2000/svg" width="240" height="88" font-family="CellFixture" font-size="10" style="line-height:1.2">
            <defs><font horiz-adv-x="1000" vert-adv-y="1000" vert-origin-x="500" vert-origin-y="800">
                <font-face font-family="CellFixture" units-per-em="1000" ascent="800" descent="200"/>
                <glyph unicode="A" d="M0 0H400V800H0Z"/>
                <glyph unicode="Z" horiz-adv-x="0" d="M0 0H400V800H0Z"/>
                <glyph unicode="V" horiz-adv-x="300" vert-adv-y="1500"><rect width="300" height="800"/></glyph>
                <glyph unicode="&#x20000;" d="M0 0H400V800H0Z"/>
                <glyph unicode=" " horiz-adv-x="500"/>
            </font></defs>
            $content
        </svg>
    """.trimIndent()))
}
