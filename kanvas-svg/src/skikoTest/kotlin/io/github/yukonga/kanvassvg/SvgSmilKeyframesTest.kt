package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SvgSmilKeyframesTest {
    @Test
    fun pathSandwichAndPointListsFollowTheSampleAcrossDrawBoundsAndHits() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="90" height="36">
                <path id="box" d="M0 0H10V10H0Z" fill="red">
                    <animate attributeName="d" values="M0 0h10v10h-10z;M40 0H50V10H40Z" dur="2s"/>
                    <animate attributeName="d" to="M60 0H70V10H60Z" dur="2s"/>
                </path>
                <polygon id="poly" points="0,12 10,12 10,22 0,22" fill="blue">
                    <animate attributeName="points" to="40,12 50,12 50,22 40,22" dur="2s"/>
                </polygon>
                <path fill="lime" style="d: path('M70 24H80V34H70Z') !important">
                    <animate attributeName="d" from="M0 24H10V34H0Z" to="M40 24H50V34H40Z" dur="2s"/>
                </path>
            </svg>
        """.trimIndent()))
        val halfway = SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1000L }
        // The lower d animation is at x=20. The second moves halfway from there to 60, not from the XML base.
        fun checkHalfway() {
            val pixels = assertNotNull(doc.render(halfway)).bitmap.toPixelMap()
            assertEquals(Color.Red, pixels[45, 5])
            assertEquals(Color.Transparent, pixels[35, 5])
            assertEquals(Color.Blue, pixels[25, 17])
            assertEquals(Color.Green, pixels[75, 29])
            assertEquals(Color.Transparent, pixels[25, 29])
        }
        checkHalfway()
        assertEquals("box", doc.hitTest(45f, 5f, halfway)?.elementId)
        assertEquals("poly", doc.hitTest(25f, 17f, halfway)?.elementId)
        assertEquals(SvgRect(40f, 0f, 10f, 10f), doc.measureElementBounds("box", halfway))
        val initial = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f })).bitmap.toPixelMap()
        assertEquals(Color.Red, initial[5, 5])
        assertEquals(Color.Blue, initial[5, 17])
        assertEquals(Color.Transparent, initial[45, 5])
        checkHalfway()
    }

    @Test
    fun smallMorphDoesNotReplaceAnImportantPathThatRoundsToTheSameIntegers() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="12" height="20">
                <g transform="scale(10000000 1)" fill="red">
                    <path style="d: path('M 0 0 H 0 V 10 H 0 Z') !important">
                        <animate attributeName="d" values="M0 0H4e-7V10H0Z;M0 0H8e-7V10H0Z" dur="1s"/>
                    </path>
                    <path transform="translate(0 10)">
                        <animate attributeName="d" values="M0 0H4e-7V10H0Z;M0 0H8e-7V10H0Z" dur="1s"/>
                    </path>
                </g>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 500L })).bitmap.toPixelMap()
        // The ordinary morph is six pixels wide. The !important path has zero width.
        assertEquals(Color.Transparent, pixels[3, 5])
        assertEquals(Color.Red, pixels[3, 15])
        assertEquals(Color.Transparent, pixels[9, 15])
    }

    @Test
    fun sharedMorphUsesEachInstancesWindingRuleAndKeepsXmlBelowInlineStyle() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="72" height="16">
                <defs>
                    <path id="ring">
                        <animate attributeName="d" dur="1s"
                            values="M0 0H16V16H0ZM4 4H12V12H4Z;M8 0H24V16H8ZM12 4H20V12H12Z"/>
                    </path>
                </defs>
                <use href="#ring" fill-rule="evenodd" fill="red"/>
                <use href="#ring" x="24" fill-rule="nonzero" fill="blue"/>
                <path style="d: path('M60 0H70V16H60Z')" fill="lime">
                    <animate attributeName="d" attributeType="XML" values="M48 0H56V16H48Z;M50 0H58V16H50Z" dur="1s"/>
                </path>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 500L })).bitmap.toPixelMap()
        assertEquals(Color.Red, pixels[6, 8])
        assertEquals(Color.Transparent, pixels[12, 8])
        assertEquals(Color.Blue, pixels[36, 8])
        assertEquals(Color.Transparent, pixels[53, 8])
        assertEquals(Color.Green, pixels[65, 8])
    }

    @Test
    fun longExponentsAreNotTruncatedBeforeSubtractingFractionDigits() = svgRasterTest {
        val large = "0." + "0".repeat(1000) + "1e10000"
        val small = "0." + "0".repeat(10000) + "8e10000"
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="16" height="8">
                <rect width="8" height="8" fill="red">
                    <animate attributeName="opacity" from="1" to="$large" dur="1s"/>
                </rect>
                <rect x="8" width="8" height="8" fill="blue">
                    <animate attributeName="opacity" from="0" to="$small" dur="1s"/>
                </rect>
            </svg>
        """.trimIndent()).getOrThrow()
        val pixels = doc.renderResult(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 250L }).getOrThrow().bitmap.toPixelMap()
        assertEquals(Color.Red, pixels[4, 4])
        assertEquals(Color(0x330000ff), pixels[12, 4]) // 25% of 0.8
    }

    @Test
    fun distinctPathKeyframesSurviveCacheReplacementAndBackwardSeeks() = svgRasterTest {
        val values = (0 until 200).joinToString(";") { "M$it 0h4v4h-4z" }
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="204" height="4">
                <path id="box"><animate attributeName="d" values="$values" dur="2s" calcMode="discrete"/></path>
            </svg>
        """.trimIndent()).getOrThrow()
        for (i in 199 downTo 0) {
            val options = SvgRenderOptions { sampleTimeMillis = i * 10L + 5L }
            assertEquals(SvgRect(i.toFloat(), 0f, 4f, 4f), doc.measureElementBounds("box", options))
        }
    }

    @Test
    fun compactMorphKeepsAdjacentDecimalsAndExponentsAcrossSeeks() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="32" height="10">
                <path id="box">
                    <animate attributeName="d" dur="2s" fill="freeze"
                        values="M.5.5 8.5.5v8h-8z; M2.05e1.5 28.5.5v8h-8z; M.5.5 8.5.5v8h-8z; "/>
                </path>
            </svg>
        """.trimIndent()))
        fun bounds(time: Long) = doc.measureElementBounds("box", SvgRenderOptions { sampleTimeMillis = time })
        assertEquals(SvgRect(10.5f, 0.5f, 8f, 8f), bounds(500L))
        assertEquals(SvgRect(0.5f, 0.5f, 8f, 8f), bounds(2000L))
        assertEquals(SvgRect(20.5f, 0.5f, 8f, 8f), bounds(1000L))
    }

    @Test
    fun pathShorthandIsDiscreteAgainstLonghandInSmilAndCss() = svgRasterTest {
        val shapes = listOf(
            "M0 0H10V10H0Z" to "M40 0L50 0V10H40Z",
            "M0 0H10V10H0Z" to "M40 0H50L50 10H40Z",
            "M0 0S10 0 10 0V10H0Z" to "M40 0C40 0 50 0 50 0V10H40Z",
            "M0 0T10 0V10H0Z" to "M40 0Q40 0 50 0V10H40Z",
        )
        for ((from, to) in shapes) {
            val doc = assertNotNull(parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="50" height="20">
                    <style>
                        @keyframes move { from { d: path('$from') } to { d: path('$to') } }
                        #css { animation: move 1s linear }
                    </style>
                    <path d="$from" fill="red"><animate attributeName="d" from="$from" to="$to" dur="1s"/></path>
                    <path id="css" d="$from" transform="translate(0 10)" fill="red"/>
                </svg>
            """.trimIndent()))
            for (time in listOf(250L, 750L)) {
                val pixels = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = time })).bitmap.toPixelMap()
                for (y in listOf(5, 15)) {
                    assertEquals(Color.Red, pixels[if (time == 250L) 5 else 45, y], "$from at $time ms, y=$y")
                    assertEquals(Color.Transparent, pixels[if (time == 250L) 15 else 35, y])
                }
            }
        }
    }

    @Test
    fun pathSandwichRetainsShorthandWhenCheckingToCompatibility() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="70" height="10">
                <path id="box" d="M0 0H10V10H0Z">
                    <animate attributeName="d" values="M0 0H10V10H0Z;M40 0H50V10H40Z" dur="1s"/>
                    <animate attributeName="d" to="M60 0L70 0L70 10L60 10Z" dur="1s"/>
                </path>
            </svg>
        """.trimIndent()))
        val early = SvgRenderOptions { sampleTimeMillis = 250L }
        val late = SvgRenderOptions { sampleTimeMillis = 750L }
        assertEquals(SvgRect(10f, 0f, 10f, 10f), doc.measureElementBounds("box", early))
        assertEquals(SvgRect(60f, 0f, 10f, 10f), doc.measureElementBounds("box", late))
    }

    @Test
    fun smoothControlsReflectAcrossTheInterpolatedEndpoint() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="80" height="40">
                <path fill="red" d="M0 20Q10 0 20 20T40 20Z">
                    <animate attributeName="d" to="M40 20q10 -20 20 0t20 0z" dur="1s"/>
                </path>
                <path fill="blue" d="M0 20C0 20 10 0 20 20S40 20 40 20Z" transform="translate(0 -10)">
                    <animate attributeName="d" to="M40 20c0 0 10 -20 20 0s20 0 20 0z" dur="1s"/>
                </path>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 500L })).bitmap.toPixelMap()
        assertEquals(Color.Red, pixels[50, 26])
        assertEquals(Color.Blue, pixels[50, 14])
        assertEquals(Color.Transparent, pixels[50, 34])
    }

    @Test
    fun implicitRepetitionsAndCompatibleByApplyToPathGeometry() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="60" height="20">
                <path id="repeat" d="M0 0 10 0V5 10H0Z">
                    <animate attributeName="d" to="M40 0L50 0V5V10H40Z" dur="1s"/>
                </path>
                <path id="by" d="M10 10H20V20H10Z">
                    <animate attributeName="d" by="M40 0H40V0H40Z" dur="1s"/>
                </path>
            </svg>
        """.trimIndent()))
        val halfway = SvgRenderOptions { sampleTimeMillis = 500L }
        assertEquals(SvgRect(20f, 0f, 10f, 10f), doc.measureElementBounds("repeat", halfway))
        assertEquals(SvgRect(30f, 10f, 10f, 10f), doc.measureElementBounds("by", halfway))
    }

    @Test
    fun incompatiblePathAdditionHasNoEffectDuringAnimationOrFreeze() = svgRasterTest {
        val base = "M0 0H10V10H0Z"
        val short = "M20 0H30V10H20Z"
        val long = "M40 0L50 0V10H40Z"
        for (attributes in listOf(
            "from='$short' by='$long'",
            "by='$long'",
            "additive='sum' from='$long' to='M50 0L60 0V10H50Z'",
            "additive='sum' values='$long;$short'",
        )) {
            val doc = assertNotNull(parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="80" height="30">
                    <path id="box" d="$base">
                        <animate attributeName="d" $attributes dur="1s" fill="freeze"/>
                    </path>
                </svg>
            """.trimIndent()))
            for (time in listOf(250L, 750L, 1500L)) {
                val sample = SvgRenderOptions { sampleTimeMillis = time }
                assertEquals(SvgRect(0f, 0f, 10f, 10f), doc.measureElementBounds("box", sample), "$attributes at $time ms")
            }
        }
    }

    @Test
    fun nonzeroArcFlagFractionsSelectLargeSweepingArcInSmilAndCss() = svgRasterTest {
        val small = "M10 40A20 20 0 0 0 34 40Z"
        val large = "M10 40A20 20 0 1 1 34 40Z"
        for ((from, to) in listOf(small to large, large to small)) {
            val doc = assertNotNull(parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="88" height="48">
                    <style>
                        @keyframes sweep { from { d: path('$from') } to { d: path('$to') } }
                        #css { animation: sweep 1s linear forwards }
                    </style>
                    <path d="$from" fill="red"><animate attributeName="d" from="$from" to="$to" dur="1s" fill="freeze"/></path>
                    <path id="css" d="$from" transform="translate(44 0)" fill="red"/>
                </svg>
            """.trimIndent()))
            // Only large-arc=1 and sweep=1 reaches above y=20.
            for (time in listOf(0L, 250L, 750L, 1000L)) {
                val pixels = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = time })).bitmap.toPixelMap()
                val zero = if (from == small) time == 0L else time == 1000L
                val expected = if (zero) Color.Transparent else Color.Red
                assertEquals(expected, pixels[22, 16], "SMIL from $from at $time ms")
                assertEquals(expected, pixels[66, 16], "CSS from $from at $time ms")
            }
        }
    }

    @Test
    fun malformedPointsKeepOnlyCompletedPairsWithAndWithoutSet() = svgRasterTest {
        for ((points, painted) in listOf(
            ",0,0 10,0 10,10 0,10" to false,
            "0,0 10,0,,10,10 0,10" to false,
            "0,0 10,0 10 , ,10 0,10" to false,
            "0,0 10,0+10,10 0,10" to false,
            "0,0 10,0 10+10 0,10" to false,
            "0,0 10,0 10;10 0,10" to false,
            "0,0 10,0 10,10 0,10 99" to true,
            "0,0 10,0 10,10 0,10," to true,
            "0,0 10,0 10,10 0,10,,35,0 35,10" to true,
            "0 , 0 1e1,0,10 10 0,+10" to true,
        )) {
            val doc = assertNotNull(parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="40" height="20">
                    <polygon fill="red" points="$points"/>
                    <polygon fill="red" transform="translate(0 10)" points="20,0 30,0 30,10 20,10">
                        <set attributeName="points" to="$points" dur="1s"/>
                    </polygon>
                </svg>
            """.trimIndent()))
            val pixels = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 500L })).bitmap.toPixelMap()
            for (y in listOf(5, 15)) {
                assertEquals(if (painted) Color.Red else Color.Transparent, pixels[5, y], "$points at y=$y")
                assertEquals(Color.Transparent, pixels[25, y], "$points at y=$y")
            }
        }
    }

    @Test
    fun mixedUnitsUseTheNestedViewportAxesAndNormalizedDiagonal() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="240" height="160">
                <svg x="12" y="8" width="200" height="120" viewBox="0 0 100 60">
                    <rect id="moving" width="6" height="6" fill="red">
                        <animate attributeName="x" from="10" to="70%" dur="1s"/>
                        <animate attributeName="y" from="8px" to="60%" dur="1s"/>
                    </rect>
                    <circle cx="72" cy="30" r="4" fill="blue">
                        <animate attributeName="r" to="25%" dur="1s"/>
                    </circle>
                    <rect y="48" width="4" height="4" fill="lime">
                        <animate attributeName="x" from="0px" to="50%" dur="1s"/>
                    </rect>
                    <rect x="10%" y="38" width="4" height="4" fill="yellow">
                        <animate attributeName="x" by="20" dur="1s"/>
                    </rect>
                </svg>
            </svg>
        """.trimIndent()))
        val options = SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 500L }
        val pixels = assertNotNull(doc.render(options)).bitmap.toPixelMap()
        assertEquals(SvgRect(92f, 52f, 12f, 12f), doc.measureElementBounds("moving", options))
        assertEquals(Color.Red, pixels[98, 58])
        // Center (156,68), radius 2 * (4 + 25% * sqrt((100²+60²)/2)) / 2 = 24.62 pixels.
        assertEquals(Color.Blue, pixels[178, 68])
        assertEquals(Color.Transparent, pixels[182, 68])
        assertEquals(Color.Green, pixels[66, 108])
        assertEquals(Color.Yellow, pixels[56, 88])
    }

    @Test
    fun pacedMixedUnitsRecomputeDistancesAgainstTheAnimatedViewBox() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="200" height="80">
                <svg width="200" height="80" viewBox="0 0 80 40" preserveAspectRatio="none">
                    <rect width="5" height="10" fill="red">
                        <animate attributeName="x" values="10;30px;90%" calcMode="paced" dur="2s"/>
                    </rect>
                    <animate attributeName="viewBox" from="0 0 80 40" to="0 0 120 40" dur="2s"/>
                </svg>
            </svg>
        """.trimIndent()))
        fun pixels(time: Long) = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = time }))
            .bitmap.toPixelMap()
        // Halfway: viewBox width 100; halfway from 10 to 90 is 50, not the middle keyframe 30.
        val middle = pixels(1000L)
        assertEquals(Color.Red, middle[105, 10])
        assertEquals(Color.Transparent, middle[65, 10])
        // Quarter: width 90; x = 10 + (81 - 10)/4 = 27.75, scaled by 200/90.
        assertEquals(Color.Red, pixels(500L)[66, 10])
        assertEquals(Color.Red, pixels(1000L)[105, 10])
    }

    @Test
    fun targetColorSpaceControlsInterpolationAndPacingWithoutCapturingCurrentColor() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="64" height="12">
                <style>.linear { color-interpolation: linearRGB }</style>
                <g class="linear">
                    <rect width="12" height="12">
                        <animate attributeName="fill" from="black" to="white" dur="1s" color-interpolation="sRGB"/>
                    </rect>
                    <rect x="16" width="12" height="12" style="color-interpolation:sRGB">
                        <animate attributeName="fill" from="black" to="white" dur="1s"/>
                    </rect>
                    <rect x="32" width="12" height="12">
                        <animateColor attributeName="fill" values="black;#404040;white" calcMode="paced" dur="1s"/>
                    </rect>
                </g>
                <rect x="48" width="12" height="12">
                    <animate attributeName="fill" from="currentColor" to="black" dur="1s"/>
                </rect>
            </svg>
        """.trimIndent()))
        fun pixels(color: Color) = assertNotNull(doc.render(SvgRenderOptions {
            maxRasterScale = 1f
            sampleTimeMillis = 500L
            currentColor = color
        })).bitmap.toPixelMap()
        val first = pixels(Color.Red)
        assertEquals(Color(0xffbcbcbc), first[6, 6])
        assertEquals(Color(0xff808080), first[22, 6])
        assertEquals(Color(0xffbcbcbc), first[38, 6])
        assertEquals(Color(0xff800000), first[54, 6])
        assertEquals(Color(0xff000080), pixels(Color.Blue)[54, 6])
        assertEquals(Color(0xff800000), pixels(Color.Red)[54, 6])
    }

    @Test
    fun toOnlyUsesTheCurrentCascadedBaseAndDiscreteRepeatsDoNotMutateSharedFrames() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="24">
                <style>#bar { x: var(--origin) }</style>
                <rect id="bar" x="0" width="8" height="10" fill="red">
                    <animate attributeName="x" to="50%" dur="3s"/>
                </rect>
                <rect y="12" width="8" height="10" fill="blue">
                    <animateTransform attributeName="transform" type="translate" values="0;10;30"
                        calcMode="discrete" repeatCount="3" accumulate="sum" dur="1s"/>
                </rect>
            </svg>
        """.trimIndent()))
        fun pixels(origin: String) = assertNotNull(doc.render(SvgRenderOptions {
            maxRasterScale = 1f
            sampleTimeMillis = 1500L
            cssVariables = mapOf("--origin" to origin)
        })).bitmap.toPixelMap()
        val first = pixels("10px")
        assertEquals(Color.Red, first[34, 5])
        assertEquals(Color.Blue, first[44, 17])
        val second = pixels("30px")
        assertEquals(Color.Transparent, second[34, 5])
        assertEquals(Color.Red, second[44, 5])
        assertEquals(Color.Blue, second[44, 17])
    }

    @Test
    fun clickRestartAndSeekDoNotChangeTheEventFreeSample() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="110" height="12">
                <rect id="button" width="8" height="12"/>
                <rect width="8" height="12" fill="red">
                    <animate attributeName="x" begin="0s;button.click" values="10;20;90" dur="2s" calcMode="paced"/>
                </rect>
            </svg>
        """.trimIndent()))
        val controller = SvgAnimationController(doc)
        val options = SvgRenderOptions { maxRasterScale = 1f }
        fun frame() = assertNotNull(doc.render(controller.renderOptions(options))).bitmap.toPixelMap()
        controller.advance(0L)
        controller.advance(500_000_000L)
        controller.pointerDown(4f, 6f)
        controller.pointerUp(4f, 6f)
        controller.advance(1_000_000_000L)
        val restarted = frame()
        assertEquals(Color.Red, restarted[34, 6])
        assertEquals(Color.Transparent, restarted[54, 6])
        val plain = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1000L })).bitmap.toPixelMap()
        assertEquals(Color.Red, plain[54, 6])
        assertEquals(Color.Red, frame()[34, 6])
        controller.seekTo(0L)
        controller.seekTo(1000L)
        assertEquals(Color.Red, frame()[54, 6])
    }

    @Test
    fun restartChangesSandwichPriorityEvenWhenSeekingBackwards() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="90" height="10">
                <rect id="r" width="5" height="10">
                    <animate attributeName="x" begin="0s;1.5s" from="0" to="40" dur="2s"/>
                    <animate attributeName="x" begin="1s" from="60" to="80" dur="2s"/>
                </rect>
            </svg>
        """.trimIndent()))
        fun bounds(time: Long) = doc.measureElementBounds("r", SvgRenderOptions { sampleTimeMillis = time })
        assertEquals(SvgRect(10f, 0f, 5f, 10f), bounds(2000L))
        assertEquals(SvgRect(62.5f, 0f, 5f, 10f), bounds(1250L))
        assertEquals(SvgRect(0f, 0f, 5f, 10f), bounds(1500L))
    }

    @Test
    fun precomputedIntervalsStillConsumeTheFrameBudget() = svgRasterTest {
        val starts = List(32) { "0s" }.joinToString(";")
        val animations = """<animate attributeName="x" begin="$starts" from="0" to="4" dur="1s"/>""".repeat(600)
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="8" height="8">
                <rect width="4" height="8">$animations</rect>
            </svg>
        """.trimIndent()))
        assertEquals(1000L, doc.animationDurationMillis)
        assertEquals(SvgFailureReason.RenderLimitExceeded, doc.renderResult().failureOrNull()?.reason)
    }
}
