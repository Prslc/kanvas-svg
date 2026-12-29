package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SvgSmilContextTest {
    @Test
    fun expandedKeyframeLimitIsReportedBeforeExposingTheDocument() = svgRasterTest {
        val path = "M0 0" + "H1".repeat(4095)
        val set = """<set attributeName="d" to="$path" dur="1s"/>"""
        fun source(count: Int) = """<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"><path>${set.repeat(count)}</path></svg>"""
        for (mode in listOf(SvgInput.Default, SvgInput.Readme)) {
            val options = SvgParseOptions { input = mode }
            val doc = assertNotNull(parseSvgDocumentResult(source(64), options).getOrNull())
            assertEquals(8f, doc.intrinsicWidth)
            assertTrue(doc.isAnimated)
            assertEquals(1000L, doc.animationDurationMillis)
            assertEquals(SvgFailureReason.ComplexityLimitExceeded, parseSvgDocumentResult(source(65), options).failureOrNull()?.reason)
        }
    }

    @Test
    fun intervalPlanOverflowIsAlsoReportedDuringParsing() = svgRasterTest {
        val starts = (0 until 64).joinToString(";") { "${it}s" }
        val set = """<set attributeName="fill" to="red" begin="$starts" dur="1s"/>"""
        val source = """<svg xmlns="http://www.w3.org/2000/svg"><rect>${set.repeat(512)}</rect></svg>"""
        assertEquals(SvgFailureReason.ComplexityLimitExceeded, parseSvgDocumentResult(source).failureOrNull()?.reason)
    }

    @Test
    fun sharedCssPathStillChargesEachSampledOutputEvenInDefinitions() = svgRasterTest {
        val path = "M0 0" + "H1".repeat(4095)
        val target = """<path><animate attributeName="d" to="M0 0Z" dur="1s"/></path>"""
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="8" height="8">
                <style>path { d: path("$path") }</style>
                <defs>${target.repeat(512)}</defs>
                <rect width="8" height="8" fill="red"/>
            </svg>
        """.trimIndent()))
        // Incompatible paths interpolate discretely: the first sample selects the long CSS base.
        assertEquals(SvgFailureReason.RenderLimitExceeded, doc.renderResult().failureOrNull()?.reason)
        val after = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1000L }))
        assertEquals(Color.Red, after.bitmap.toPixelMap()[4, 4])
    }

    @Test
    fun pathInterpolationAndFormattingBothConsumeFrameWork() = svgRasterTest {
        val from = "M0 0" + "H1".repeat(4095)
        val to = "M0 0" + "H3".repeat(4095)
        val track = """<path><animate attributeName="d" from="$from" to="$to" dur="2s"/></path>"""
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="8" height="8">
                <defs>${track.repeat(8)}</defs>
                <rect width="8" height="8" fill="blue"/>
            </svg>
        """.trimIndent()))
        // At the endpoint the compiled arrays can be reused. Halfway, every path also
        // needs an interpolated command stream before it can be serialized.
        assertEquals(Color.Blue, assertNotNull(doc.render()).bitmap.toPixelMap()[4, 4])
        assertEquals(SvgFailureReason.RenderLimitExceeded, doc.renderResult(halfway).failureOrNull()?.reason)
    }

    @Test
    fun contextualColorParsingChargesTheOriginalExpressionForEachInstance() = svgRasterTest {
        val color = "light-dark(currentColor,${" ".repeat(49152)}white)"
        val use = """<use href="#box" color="blue"/>"""
        fun document(count: Int) = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="8" height="8">
                <defs><rect id="box" width="8" height="8">
                    <animate attributeName="fill" from="$color" to="white" dur="2s"/>
                </rect></defs>
                ${use.repeat(count)}
            </svg>
        """.trimIndent()))
        assertEquals(Color(0xff8080ff), assertNotNull(document(1).render(halfway)).bitmap.toPixelMap()[4, 4])
        assertEquals(SvgFailureReason.RenderLimitExceeded, document(48).renderResult(halfway).failureOrNull()?.reason)
    }

    @Test
    fun toUsesTheInstanceBaseRegardlessOfHostOrder() = svgRasterTest {
        val black = """<use href="#box" fill="black"/>"""
        val blue = """<use href="#box" x="12" fill="blue"/>"""
        for (hosts in listOf(black + blue, blue + black)) {
            val doc = assertNotNull(parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="24" height="10">
                    <defs fill="red">
                        <rect id="box" width="10" height="10">
                            <animate attributeName="fill" to="white" dur="2s"/>
                        </rect>
                    </defs>
                    $hosts
                </svg>
            """.trimIndent()))
            val pixels = assertNotNull(doc.render(halfway)).bitmap.toPixelMap()
            assertEquals(Color(0xff808080), pixels[5, 5])
            assertEquals(Color(0xff8080ff), pixels[17, 5])
        }
    }

    @Test
    fun additiveAndCurrentColorRespectShadowSelectorsAndInheritance() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="24" height="34">
                <style>defs rect { fill:red; color:blue }</style>
                <defs><g id="stack">
                    <rect width="10" height="10">
                        <animate attributeName="fill" by="#00ff00" dur="2s"/>
                    </rect>
                    <rect y="12" width="10" height="10">
                        <animate attributeName="fill" from="currentColor" to="white" dur="2s"/>
                    </rect>
                    <rect y="24" width="10" height="10" fill="currentColor">
                        <animate attributeName="fill" to="white" dur="2s"/>
                        <animate attributeName="fill" to="black" dur="2s"/>
                    </rect>
                </g></defs>
                <use href="#stack" fill="black" color="red"/>
                <use href="#stack" x="12" fill="blue" color="lime"/>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(doc.render(halfway)).bitmap.toPixelMap()
        assertEquals(Color(0xff008000), pixels[5, 5])
        assertEquals(Color(0xff0080ff), pixels[17, 5])
        assertEquals(Color(0xffff8080), pixels[5, 17])
        assertEquals(Color(0xff80ff80), pixels[17, 17])
        assertEquals(Color(0xff804040), pixels[5, 29])
        assertEquals(Color(0xff408040), pixels[17, 29])
    }

    @Test
    fun gradientPacingUsesEffectiveUnitsAndPaintedViewport() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="34">
                <defs>
                    <linearGradient id="box">
                        <animate attributeName="x2" values="0.1;0.5;90%" calcMode="paced" dur="2s"/>
                        <stop offset="0" stop-color="red"/><stop offset="0.8" stop-color="red"/>
                        <stop offset="0.8" stop-color="blue"/><stop offset="1" stop-color="blue"/>
                    </linearGradient>
                    <linearGradient id="fractions" href="#box"/>
                    <animate href="#fractions" attributeName="x2" values="0.1;0.5;0.9" calcMode="paced" dur="2s"/>
                    <linearGradient id="template" href="#box"/>
                    <animate href="#template" attributeName="x2" values="10;20;90%" calcMode="paced" dur="2s"/>
                    <linearGradient id="user" href="#template" gradientUnits="userSpaceOnUse"/>
                </defs>
                <rect width="100" height="10" fill="url(#box)"/>
                <rect y="12" width="100" height="10" fill="url(#fractions)"/>
                <svg y="24" width="40" height="10">
                    <rect width="40" height="10" fill="url(#user)"/>
                </svg>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(doc.render(halfway)).bitmap.toPixelMap()
        // Object bounding box: x2 = .5, color boundary = .8 * 50 = 40.
        assertEquals(Color.Red, pixels[37, 5])
        assertEquals(Color.Blue, pixels[43, 5])
        assertEquals(pixels[37, 17], pixels[37, 5])
        assertEquals(pixels[43, 17], pixels[43, 5])
        // User space: x2 = (10 + .9 * 40) / 2 = 23, boundary = 18.4.
        assertEquals(Color.Red, pixels[16, 29])
        assertEquals(Color.Blue, pixels[20, 29])
    }

    @Test
    fun frozenGradientCoordinatesReplayInEachPaintedViewportAfterTheLowerTrackEnds() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="200" height="24">
                <defs>
                    <linearGradient id="base">
                        <animate attributeName="x2" values="20;0;100%" calcMode="paced" dur="2s"/>
                        <animate attributeName="x2" to="80%" dur="2s" end="1s" fill="freeze"/>
                        <stop offset="0" stop-color="red"/><stop offset="0.9" stop-color="red"/>
                        <stop offset="0.9" stop-color="blue"/><stop offset="1" stop-color="blue"/>
                    </linearGradient>
                    <linearGradient id="paint" href="#base" gradientUnits="userSpaceOnUse"/>
                </defs>
                <svg width="100" height="10"><rect width="100" height="10" fill="url(#paint)"/></svg>
                <rect y="12" width="200" height="10" fill="url(#paint)"/>
            </svg>
        """.trimIndent()))
        for (time in listOf(1000L, 1001L, 2500L)) {
            val pixels = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = time })).bitmap.toPixelMap()
            // x2 = (40 + 80)/2 or (90 + 160)/2, so the hard stops are at 54 and 112.5.
            assertEquals(Color.Red, pixels[52, 5], "$time")
            assertEquals(Color.Blue, pixels[55, 5], "$time")
            assertEquals(Color.Red, pixels[110, 17], "$time")
            assertEquals(Color.Blue, pixels[115, 17], "$time")
        }
    }

    @Test
    fun patternTilePacingUsesTheFirstDefinedCoordinateAndEffectivePatternUnits() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="200" height="46">
                <defs>
                    <pattern id="base" height="10">
                        <animate attributeName="width" values="20;0;100%" calcMode="paced" dur="2s"/>
                        <rect width="8" height="10" fill="red"/>
                    </pattern>
                    <pattern id="user" href="#base" patternUnits="userSpaceOnUse"/>
                    <pattern id="fixed" href="#user" width="30"/>
                    <pattern id="box" height="1" patternContentUnits="objectBoundingBox">
                        <animate attributeName="width" values="0.2;0;100%" calcMode="paced" dur="2s"/>
                        <rect width="0.08" height="1" fill="blue"/>
                    </pattern>
                </defs>
                <svg width="100" height="10"><rect width="100" height="10" fill="url(#user)"/></svg>
                <rect y="12" width="200" height="10" fill="url(#user)"/>
                <rect y="24" width="100" height="10" fill="url(#fixed)"/>
                <rect y="36" width="100" height="10" fill="url(#box)"/>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(doc.render(halfway)).bitmap.toPixelMap()
        // The second tile starts at x = 40, 90, 30, and .4 * 100 respectively.
        assertEquals(Color.Red, pixels[42, 5])
        assertEquals(Color.Transparent, pixels[50, 5])
        assertEquals(Color.Red, pixels[93, 17])
        assertEquals(Color.Red, pixels[33, 29])
        assertEquals(Color.Transparent, pixels[43, 29])
        assertEquals(Color.Blue, pixels[42, 41])
        assertEquals(Color.Transparent, pixels[51, 41])
    }

    @Test
    fun textPathPacingUsesTheMeasuredCurveAndCalibratesOnlyAbsoluteDistances() = svgRasterTest {
        val animation = """<animate attributeName="startOffset" values="20;0;100%" calcMode="paced" dur="2s"/>"""
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="200" height="200">
                <defs>
                    <font horiz-adv-x="500">
                        <font-face font-family="Block" units-per-em="1000" ascent="800" descent="200"/>
                        <glyph unicode="A" d="M0 0H400V800H0Z"/>
                    </font>
                    <path id="p" d="M0 24H100" pathLength="50"/>
                </defs>
                <text font-size="10" font-family="Block" fill="red"><textPath path="M0 12H100">A$animation</textPath></text>
                <text font-size="10" font-family="Block" fill="blue"><textPath href="#p">A$animation</textPath></text>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(doc.render(halfway)).bitmap.toPixelMap()
        // Measured distance is 100 in both cases. The first leg is 20 or 40.
        assertEquals(Color.Red, pixels[42, 8])
        assertEquals(Color.Transparent, pixels[47, 8])
        assertEquals(Color.Blue, pixels[32, 20])
        assertEquals(Color.Transparent, pixels[42, 20])
    }

    @Test
    fun fontSizePacingUsesParentSizeForPercentAndEm() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="24" font-size="20px">
                <rect id="percent" font-size="10px" x="1em" width="4" height="10">
                    <animate attributeName="font-size" values="10px;20px;150%" calcMode="paced" dur="2s"/>
                </rect>
                <rect id="em" font-size="10px" x="1em" y="12" width="4" height="10">
                    <animate attributeName="font-size" values="10px;20px;1.5em" calcMode="paced" dur="2s"/>
                </rect>
            </svg>
        """.trimIndent()))
        assertEquals(SvgRect(20f, 0f, 4f, 10f), doc.measureElementBounds("percent", halfway))
        assertEquals(SvgRect(20f, 12f, 4f, 10f), doc.measureElementBounds("em", halfway))
    }

    @Test
    fun pacingFollowsTheViewportOfEachUseAndNestedSvg() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="160" height="24">
                <defs><symbol id="bar">
                    <rect width="4" height="10" fill="red">
                        <animate attributeName="x" values="10;20;90%" calcMode="paced" dur="2s"/>
                    </rect>
                </symbol></defs>
                <use href="#bar" width="40" height="10"/>
                <use href="#bar" x="60" width="80" height="10"/>
                <svg y="12" width="80" height="10"><use href="#bar" width="50%" height="10"/></svg>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(doc.render(halfway)).bitmap.toPixelMap()
        // 40-unit instance: x = (10 + 36) / 2 = 23. 80-unit instance: x = (10 + 72) / 2 = 41.
        assertEquals(Color.Red, pixels[24, 5])
        assertEquals(Color.Transparent, pixels[28, 5])
        assertEquals(Color.Red, pixels[102, 5])
        assertEquals(Color.Transparent, pixels[106, 5])
        assertEquals(Color.Red, pixels[24, 17])
        assertEquals(Color.Transparent, pixels[28, 17])
    }

    @Test
    fun descendantsSeeTheAnimatedAncestorCascadeThroughUnanimatedGroups() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="48" height="10">
                <g fill="red" color="red">
                    <g>
                        <rect width="10" height="10"><animate attributeName="fill" to="white" dur="2s"/></rect>
                        <rect x="12" width="10" height="10"><animate attributeName="fill" by="lime" dur="2s"/></rect>
                        <rect x="24" width="10" height="10">
                            <animate attributeName="fill" from="currentColor" to="white" dur="2s"/>
                        </rect>
                    </g>
                    <set attributeName="fill" to="black" dur="2s"/>
                    <set attributeName="color" to="blue" dur="2s"/>
                </g>
                <g>
                    <set attributeName="color-interpolation" to="linearRGB" dur="2s"/>
                    <rect x="36" width="10" height="10"><animate attributeName="fill" from="black" to="white" dur="2s"/></rect>
                </g>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(doc.render(halfway)).bitmap.toPixelMap()
        assertEquals(Color(0xff808080), pixels[5, 5])
        assertEquals(Color(0xff008000), pixels[17, 5])
        assertEquals(Color(0xff8080ff), pixels[29, 5])
        assertEquals(Color(0xffbcbcbc), pixels[41, 5])
    }

    @Test
    fun importantDependenciesWinBeforeSamplingColorAndLengthTracks() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="10">
                <rect width="10" height="10" style="color-interpolation:sRGB !important">
                    <set attributeName="color-interpolation" to="linearRGB" dur="2s"/>
                    <animate attributeName="fill" from="black" to="white" dur="2s"/>
                </rect>
                <rect x="12" width="10" height="10" style="color:blue !important">
                    <set attributeName="color" to="red" dur="2s"/>
                    <animate attributeName="fill" from="currentColor" to="white" dur="2s"/>
                </rect>
                <rect width="4" height="10" fill="red" style="font-size:10px !important">
                    <set attributeName="font-size" to="30px" dur="2s"/>
                    <animate attributeName="x" values="20;0;10em" calcMode="paced" dur="2s"/>
                </rect>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(doc.render(halfway)).bitmap.toPixelMap()
        assertEquals(Color(0xff808080), pixels[5, 5])
        assertEquals(Color(0xff8080ff), pixels[17, 5])
        assertEquals(Color.Red, pixels[42, 5])
        assertEquals(Color.Transparent, pixels[48, 5])
    }

    @Test
    fun colorInterpolationPrecedesColorInDocumentShadowAndFrozenSamples() = svgRasterTest {
        val color = """<animate attributeName="color" to="white" dur="2s" end="1s" fill="freeze"/>"""
        val space = """<set attributeName="color-interpolation" to="linearRGB" dur="2s"/>"""
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="36" height="10" color="black" fill="currentColor">
                <rect id="r" width="10" height="10">$color$space</rect>
                <use x="12" href="#r"/>
                <rect x="24" width="10" height="10">$space$color</rect>
            </svg>
        """.trimIndent()))
        for (time in listOf(1000L, 2500L)) {
            val pixels = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = time })).bitmap.toPixelMap()
            for (x in listOf(5, 17, 29)) assertEquals(Color(0xffbcbcbc), pixels[x, 5], "x=$x at $time")
        }
    }

    @Test
    fun frozenToUsesHoverAndActiveAtTheEndpointNotTheCurrentPointer() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="10" height="10">
                <style>rect:hover { fill: blue } g:has(rect:active) rect { fill: red }</style>
                <g><rect width="10" height="10" fill="black">
                    <animate attributeName="fill" to="white" dur="2s" end="1s" fill="freeze"/>
                </rect></g>
            </svg>
        """.trimIndent()))
        fun pixel(controller: SvgAnimationController) = assertNotNull(doc.render(controller.renderOptions())).bitmap.toPixelMap()[4, 4]
        val late = SvgAnimationController(doc)
        late.seekTo(1500L)
        late.pointerMove(5f, 5f)
        assertEquals(Color(0xff808080), pixel(late))
        val hover = SvgAnimationController(doc)
        hover.seekTo(500L)
        hover.pointerMove(5f, 5f)
        hover.seekTo(1500L)
        hover.pointerDown(5f, 5f)
        assertEquals(Color(0xff8080ff), pixel(hover))
        val press = SvgAnimationController(doc)
        press.seekTo(500L)
        press.pointerDown(5f, 5f)
        press.seekTo(1500L)
        press.pointerExit()
        assertEquals(Color(0xffff8080), pixel(press))
    }

    @Test
    fun partialToFreezesAgainstEachHostAtTheEndpointEvenOnDirectSeek() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="36" height="10">
                <defs>
                    <rect id="r" width="10" height="10">
                        <animate attributeName="fill" to="white" dur="2s" end="1s" fill="freeze"/>
                    </rect>
                    <g id="nested"><use href="#r"/></g>
                </defs>
                <use href="#r" fill="black"><set attributeName="fill" to="red" begin="2s" dur="1s"/></use>
                <use href="#nested" x="12" fill="blue"><set attributeName="fill" to="red" begin="2s" dur="1s"/></use>
                <g fill="red">
                    <set attributeName="fill" to="black" dur="2s"/>
                    <rect x="24" width="10" height="10">
                        <animate attributeName="fill" to="white" dur="2s" end="1s" fill="freeze"/>
                    </rect>
                </g>
            </svg>
        """.trimIndent()))
        fun pixels(time: Long) = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = time })).bitmap.toPixelMap()
        for (time in listOf(2500L, 1000L, 3000L)) {
            val image = pixels(time)
            assertEquals(Color(0xff808080), image[5, 5])
            assertEquals(Color(0xff8080ff), image[17, 5])
            assertEquals(Color(0xff808080), image[29, 5])
        }
        assertEquals(Color(0xff404040), pixels(500L)[5, 5])
        assertEquals(Color(0xff808080), pixels(2500L)[5, 5])
    }

    @Test
    fun frozenToReplaysLowerAnimationsAtTheirOwnEndpoints() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="10">
                <rect id="r" width="5" height="10">
                    <animate attributeName="x" from="0" to="40" dur="2s"/>
                    <animate attributeName="x" to="60" dur="2s" end="1s" fill="freeze"/>
                    <animate attributeName="x" to="90" dur="3s" end="1.5s" fill="freeze"/>
                    <set attributeName="x" to="80" begin="2s" dur="1s"/>
                </rect>
            </svg>
        """.trimIndent()))
        fun bounds(time: Long) = doc.measureElementBounds("r", SvgRenderOptions { sampleTimeMillis = time })
        // At 1s the second layer freezes at (20 + 60)/2. At 1.5s the third freezes at (40 + 90)/2.
        assertEquals(SvgRect(65f, 0f, 5f, 10f), bounds(3000L))
        assertEquals(SvgRect(80f, 0f, 5f, 10f), bounds(2500L))
        assertEquals(SvgRect(65f, 0f, 5f, 10f), bounds(1500L))
        assertEquals(SvgRect(65f, 0f, 5f, 10f), bounds(3000L))
    }

    @Test
    fun frozenToSeesTheCssAnimationOnTheParentAtTheFractionalEnd() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="10" height="10">
                <style>
                    @keyframes dark { from { fill: black } to { fill: black } }
                    g { animation: dark 100.5ms linear }
                </style>
                <g fill="red">
                    <rect width="10" height="10">
                        <animate attributeName="fill" to="white" dur="200.8ms" end="100.4ms" fill="freeze"/>
                    </rect>
                </g>
            </svg>
        """.trimIndent()))
        // The CSS animation is active at 100.4ms, but already removed at the next whole tick.
        assertEquals(Color(0xff808080), assertNotNull(doc.render(halfway)).bitmap.toPixelMap()[4, 4])
    }

    @Test
    fun replayingFrozenLayersCannotBypassTheFrameWorkLimit() = svgRasterTest {
        val layers = (1..128).joinToString("") { end ->
            """<animate attributeName="x" to="8" dur="1s" end="${end}ms" fill="freeze"/>"""
        }
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="16" height="8">
                <rect width="8" height="8" fill="blue">$layers</rect>
            </svg>
        """.trimIndent()))
        assertEquals(Color.Blue, assertNotNull(doc.render()).bitmap.toPixelMap()[4, 4])
        assertEquals(SvgFailureReason.RenderLimitExceeded, doc.renderResult(halfway).failureOrNull()?.reason)
    }

    @Test
    fun pacedViewportUnitsUseIntrinsicCssSizeEvenInNestedUserCoordinates() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="24">
                <rect id="bar" width="3" height="10" fill="red">
                    <animate attributeName="x" values="20;0;100vw" calcMode="paced" dur="2s"/>
                </rect>
                <svg y="12" width="100" height="10" viewBox="0 0 200 20"><use href="#bar"/></svg>
            </svg>
        """.trimIndent()))
        // Half the distance 20 + 100 is 60. After returning to zero, 40 units remain.
        assertEquals(SvgRect(40f, 0f, 3f, 10f), doc.measureElementBounds("bar", halfway))
        val pixels = assertNotNull(doc.render(halfway)).bitmap.toPixelMap()
        assertEquals(Color.Red, pixels[41, 5])
        assertEquals(Color.Transparent, pixels[47, 5])
        assertEquals(Color.Red, pixels[20, 14])
        assertEquals(Color.Transparent, pixels[24, 14])
    }

    @Test
    fun controllerStopsAtFirstMillisecondOutsideTheActiveInterval() = svgRasterTest {
        for ((timing, end) in listOf(
            "dur='100.4ms'" to 101L,
            "begin='.2s' dur='.1s'" to 300L,
            "dur='.1s' repeatCount='3'" to 300L,
        )) {
            val doc = assertNotNull(parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="10" height="10">
                    <rect width="10" height="10" fill="blue"><set attributeName="fill" to="red" $timing fill="remove"/></rect>
                </svg>
            """.trimIndent()))
            assertEquals(end, doc.animationDurationMillis, timing)
            val controller = SvgAnimationController(doc)
            controller.advance(0L)
            controller.advance((end - 1) * 1_000_000L)
            assertTrue(controller.needsFrames, timing)
            assertEquals(Color.Red, assertNotNull(doc.render(controller.renderOptions())).bitmap.toPixelMap()[4, 4], timing)
            controller.advance(1_000_000_000L)
            assertFalse(controller.needsFrames, timing)
            assertEquals(end, controller.currentTimeMillis, timing)
            assertEquals(Color.Blue, assertNotNull(doc.render(controller.renderOptions())).bitmap.toPixelMap()[4, 4], timing)
        }
    }

    @Test
    fun eventTriggeredFractionalEndDoesNotStopOnTheLastActiveSample() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="10" height="10">
                <rect id="trigger" width="10" height="10" fill="blue">
                    <set attributeName="fill" to="red" begin="trigger.click" dur="100.4ms"/>
                </rect>
            </svg>
        """.trimIndent()))
        val controller = SvgAnimationController(doc)
        controller.pointerDown(5f, 5f)
        controller.pointerUp(5f, 5f)
        controller.advance(0L)
        controller.advance(100_000_000L)
        assertEquals(Color.Red, assertNotNull(doc.render(controller.renderOptions())).bitmap.toPixelMap()[4, 4])
        controller.advance(200_000_000L)
        assertEquals(101L, controller.currentTimeMillis)
        assertFalse(controller.needsFrames)
        assertEquals(Color.Blue, assertNotNull(doc.render(controller.renderOptions())).bitmap.toPixelMap()[4, 4])
    }

    @Test
    fun fractionalDurationAfterADelayFreezesOnTheLastCompletedIteration() = svgRasterTest {
        for ((timing, expected) in listOf(
            "begin='1s'" to 100f,
            "begin='1s' repeatCount='indefinite' end='1010.1ms'" to 100f,
            "begin='1000.9ms' repeatCount='2'" to 100f,
            "begin='1000.9ms' repeatCount='1.25'" to 25f,
        )) {
            val doc = assertNotNull(parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="110" height="10">
                    <rect id="r" width="5" height="10">
                        <animate attributeName="x" from="0" to="100" $timing dur="10.1ms" fill="freeze"/>
                    </rect>
                </svg>
            """.trimIndent()))
            val frozen = doc.measureElementBounds("r", SvgRenderOptions { sampleTimeMillis = 1022L })
            assertEquals(SvgRect(expected, 0f, 5f, 10f), frozen, timing)
        }
    }

    @Test
    fun decimalDelayDoesNotShiftARepeatOrTheFinalFreeze() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="10">
                <rect id="r" width="5" height="10">
                    <animate attributeName="x" from="10" to="30" begin=".2s" dur=".1s" repeatCount="2" fill="freeze"/>
                </rect>
            </svg>
        """.trimIndent()))
        fun bounds(time: Long) = doc.measureElementBounds("r", SvgRenderOptions { sampleTimeMillis = time })
        assertEquals(SvgRect(10f, 0f, 5f, 10f), bounds(300L))
        assertEquals(SvgRect(30f, 0f, 5f, 10f), bounds(400L))
    }

    private val halfway = SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1000L }
}
