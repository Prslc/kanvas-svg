package io.github.yukonga.kanvassvg

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import io.github.yukonga.kanvassvg.graphics.Bitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SvgSmilAnimationTest {

    @Test
    fun forwardAndParentTargetsShareTheSameDocumentOrderSandwich() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="10">
                <defs><set href="#late" attributeName="x" to="12" dur="1s"/></defs>
                <rect id="late" width="10" height="10" fill="red">
                    <set attributeName="x" to="24" dur="0.5s"/>
                </rect>
            </svg>
        """.trimIndent()).getOrThrow()
        fun sample(millis: Long) = doc.renderResult(SvgRenderOptions {
            sampleTimeMillis = millis
            maxRasterScale = 1f
        }).getOrThrow().bitmap.toPixelMap()
        val both = sample(250)
        assertEquals(Color.Red, both[29, 5])
        assertEquals(Color.Transparent, both[17, 5])
        val earlier = sample(750)
        assertEquals(Color.Red, earlier[17, 5])
        assertEquals(Color.Transparent, earlier[29, 5])
    }

    @Test
    fun animateInterpolatesLengthsColorsAndSplineTimingWithFillFreeze() = svgRasterTest {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="40">
                <rect id="bar" x="10" y="10" width="20" height="20" fill="#ff0000">
                    <animate attributeName="x" from="10" to="70" dur="1s" fill="freeze"
                        calcMode="spline" keyTimes="0;1" keySplines="0 0 1 1"/>
                    <animateColor attributeName="fill" values="#ff0000; #00ff00; #0000ff" dur="1000ms" fill="freeze"/>
                </rect>
            </svg>
        """.trimIndent()
        val doc = assertNotNull(parseSvgDocument(svg))
        assertTrue(doc.isAnimated)
        assertEquals(1000L, doc.animationDurationMillis)

        // t = 0ms -> x = 10, fill = Red
        val p0 = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 0L })).bitmap.toPixelMap()
        assertEquals(Color.Red, p0[20, 20])
        assertEquals(Color.Transparent, p0[80, 20])

        // t = 500ms -> x = 40 (spans 40..60), fill = Green (#00ff00)
        val p500 = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 500L })).bitmap.toPixelMap()
        assertEquals(Color.Green, p500[50, 20])
        assertEquals(Color.Transparent, p500[20, 20])

        // t = 1500ms (frozen at end) -> x = 70 (spans 70..90), fill = Blue (#0000ff)
        val p1500 = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1500L })).bitmap.toPixelMap()
        assertEquals(Color.Blue, p1500[80, 20])
        assertEquals(Color.Transparent, p1500[50, 20])
    }

    @Test
    fun syncbaseChainingAdditiveAccumulateAndSetWorkTogether() = svgRasterTest {
        // First anim moves x from 0 -> 20 over 0..500ms and freezes.
        // Second anim begins at `first.end + 0.1s` (600ms), dur=400ms, repeatCount=2, by=15, accumulate="sum", additive="sum", fill="freeze":
        //   - iter 0 (600..1000ms): adds 0..15 -> at t=800ms (f=0.5), x = 20 + 7.5 = 27.5
        //   - iter 1 (1000..1400ms): adds 15 + 0..15 -> at t=1400ms (frozen at end of iter 1), x = 20 + 30 = 50!
        // `<set>` flips fill to lime during [600ms, 1400ms) and removes at 1400ms -> back to red at 1500ms.
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="90" height="30">
                <rect x="0" y="5" width="16" height="20" fill="#ff0000">
                    <animate id="first" attributeName="x" from="0" to="20" dur="0.5s" fill="freeze"/>
                    <animate id="second" attributeName="x" begin="first.end+100ms" dur="400ms" repeatCount="2"
                        by="15" additive="sum" accumulate="sum" fill="freeze"/>
                    <set attributeName="fill" to="#00ff00" begin="second.begin" end="second.end"/>
                </rect>
            </svg>
        """.trimIndent()
        val doc = assertNotNull(parseSvgDocument(svg))
        assertTrue(doc.isAnimated)
        assertEquals(1400L, doc.animationDurationMillis)

        // At t = 550ms (between first.end=500ms and second.begin=600ms): x = 20 (20..36), fill = red
        val p550 = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 550L })).bitmap.toPixelMap()
        assertEquals(Color.Red, p550[28, 15])
        assertEquals(Color.Transparent, p550[55, 15])

        // At t = 1000ms (start of 2nd iteration of `second`, active `<set>`): x = 20 + 15 = 35 (35..51), fill = green
        val p1000 = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1000L })).bitmap.toPixelMap()
        assertEquals(Color.Green, p1000[42, 15])

        // At t = 1500ms (after `second.end=1400ms`): x frozen at 20 + 30 = 50 (50..66), `<set>` removed -> fill = red
        val p1500 = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1500L })).bitmap.toPixelMap()
        assertEquals(Color.Red, p1500[58, 15])
        assertEquals(Color.Transparent, p1500[28, 15])
    }

    @Test
    fun animateTransformAndAnimateMotionMpathComposeProperly() = svgRasterTest {
        // `<mpath>` points to `#track` from (10, 10) -> (10, 50) (vertical downwards, tangent = +90deg).
        // `<animateMotion dur="1s" rotate="auto" fill="freeze"/>` at t=500ms moves origin to (10, 30) and rotates +90deg.
        // `<animateTransform type="scale" from="1" to="2" dur="1s" additive="sum" fill="freeze"/>` at t=500ms scales by 1.5.
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="50" height="60">
                <defs>
                    <path id="track" d="M 10 10 L 10 50"/>
                </defs>
                <rect x="-6" y="-2" width="12" height="4" fill="#0000ff">
                    <animateTransform attributeName="transform" type="scale" from="1" to="3" dur="1s" fill="freeze"/>
                    <animateMotion dur="1s" rotate="auto" fill="freeze">
                        <mpath href="#track"/>
                    </animateMotion>
                </rect>
            </svg>
        """.trimIndent()
        val doc = assertNotNull(parseSvgDocument(svg))
        // At t = 500ms: scale = 2 -> local rect is [-12..12, -4..4].
        // Post-multiplied / supplemental motion moves to (10, 30) and rotates +90deg -> world rect is [6..14, 18..42]!
        val p500 = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 500L })).bitmap.toPixelMap()
        assertEquals(Color.Blue, p500[10, 30])
        assertEquals(Color.Blue, p500[10, 20])
        assertEquals(Color.Blue, p500[10, 40])
        assertEquals(Color.Transparent, p500[18, 30])
    }

    @Test
    fun animatePathDataMorphsNormalizedCommandsAndViewBoxZooms() = svgRasterTest {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="40" viewBox="0 0 40 40">
                <animate attributeName="viewBox" from="0 0 40 40" to="0 0 20 20" dur="1s" fill="freeze"/>
                <path d="M 0 0 H 10 V 10 H 0 Z" fill="#ff00ff">
                    <animate attributeName="d"
                        from="M 0 0 H 10 V 10 H 0 Z"
                        to="M 0 0 H 20 V 20 H 0 Z"
                        dur="1s" fill="freeze"/>
                </path>
            </svg>
        """.trimIndent()
        val doc = assertNotNull(parseSvgDocument(svg))
        // At t = 0ms: viewBox 40x40, path 10x10 -> covers [0..10, 0..10]
        val p0 = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 0L })).bitmap.toPixelMap()
        assertEquals(Color.Magenta, p0[5, 5])
        assertEquals(Color.Transparent, p0[25, 25])

        // Halfway, the 15-unit box spans 20 pixels in the 30-unit viewBox.
        val halfway = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 500L })).bitmap.toPixelMap()
        assertEquals(Color.Magenta, halfway[17, 17])
        assertEquals(Color.Transparent, halfway[23, 23])

        // At t = 1000ms: viewBox 20x20 scaled 2x into 40x40, path morphed to 20x20 -> covers entire 40x40!
        val p1000 = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1000L })).bitmap.toPixelMap()
        assertEquals(Color.Magenta, p1000[35, 35])
    }

    @Test
    fun readmeModeAllowsSandboxedSmilAndRejectsUnsafeSmilTargets() = svgRasterTest {
        // 1. Safe declarative SMIL badge with indefinite repeat works in SvgInput.Readme!
        val safeReadmeSvg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="60" height="20">
                <defs>
                    <linearGradient id="grad">
                        <stop offset="0" stop-color="#ff0000">
                            <animate attributeName="stop-color" values="#ff0000;#00ff00;#ff0000" dur="1s" repeatCount="indefinite"/>
                        </stop>
                        <stop offset="1" stop-color="#ff0000">
                            <animate attributeName="stop-color" values="#ff0000;#00ff00;#ff0000" dur="1s" repeatCount="indefinite"/>
                        </stop>
                    </linearGradient>
                </defs>
                <rect id="pill" x="0" y="0" width="20" height="20" fill="url(#grad)"/>
                <animate href="#pill" attributeName="x" from="0" to="40" dur="1s" repeatCount="indefinite"/>
            </svg>
        """.trimIndent()
        val readmeDoc = assertNotNull(parseSvgDocument(safeReadmeSvg, SvgParseOptions { input = SvgInput.Readme }))
        assertTrue(readmeDoc.isAnimated)
        assertNull(readmeDoc.animationDurationMillis) // indefinite

        val r0 = assertNotNull(readmeDoc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 0L })).bitmap.toPixelMap()
        assertEquals(Color.Red, r0[10, 10])
        assertEquals(Color.Transparent, r0[30, 10])

        val r500 = assertNotNull(readmeDoc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 500L })).bitmap.toPixelMap()
        assertEquals(Color.Green, r500[30, 10])
        assertEquals(Color.Transparent, r500[5, 10])

        // 2. DisplayListCache Auto policy caches t=0 but does not thrash cache on non-zero animated frames
        val targetBitmap = Bitmap.createBitmap(60, 20, Bitmap.Config.ARGB_8888)
        try {
            val composeCanvas = org.jetbrains.skia.Canvas(targetBitmap.native).asComposeCanvas()
            assertTrue(readmeDoc.drawResult(composeCanvas, Size(60f, 20f), SvgRenderOptions { sampleTimeMillis = 0L }).isSuccess)
            assertTrue(readmeDoc.drawResult(composeCanvas, Size(60f, 20f), SvgRenderOptions { sampleTimeMillis = 0L }).isSuccess)
            assertEquals(1, readmeDoc.displayListCacheHits)
            assertTrue(readmeDoc.drawResult(composeCanvas, Size(60f, 20f), SvgRenderOptions { sampleTimeMillis = 250L }).isSuccess)
            assertTrue(readmeDoc.drawResult(composeCanvas, Size(60f, 20f), SvgRenderOptions { sampleTimeMillis = 500L }).isSuccess)
            assertEquals(1, readmeDoc.displayListCacheHits)
        } finally {
            targetBitmap.recycle()
        }

        // 3. Readme mode strictly rejects mutating href, style, on*, or external url(...)
        val badHrefAnim = """
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <use id="u" href="#r"/><rect id="r" width="10" height="10"/>
                <set href="#u" attributeName="href" to="https://evil.example/payload.svg#x" dur="1s"/>
            </svg>
        """.trimIndent()
        assertEquals(
            SvgFailureReason.InvalidInput,
            parseSvgDocumentResult(badHrefAnim, SvgParseOptions { input = SvgInput.Readme }).failureOrNull()?.reason,
        )

        val badStyleAnim = """
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <rect width="10" height="10"><set attributeName="style" to="fill:red" dur="1s"/></rect>
            </svg>
        """.trimIndent()
        assertEquals(
            SvgFailureReason.InvalidInput,
            parseSvgDocumentResult(badStyleAnim, SvgParseOptions { input = SvgInput.Readme }).failureOrNull()?.reason,
        )

        val badExternalUrlValue = """
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <rect width="10" height="10"><set attributeName="fill" to="url(https://evil.example/p#g)" dur="1s"/></rect>
            </svg>
        """.trimIndent()
        assertEquals(
            SvgFailureReason.InvalidInput,
            parseSvgDocumentResult(badExternalUrlValue, SvgParseOptions { input = SvgInput.Readme }).failureOrNull()?.reason,
        )

        val badExternalTarget = """
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <animate href="other.svg#r" attributeName="x" from="0" to="10" dur="1s"/>
            </svg>
        """.trimIndent()
        assertEquals(
            SvgFailureReason.InvalidInput,
            parseSvgDocumentResult(badExternalTarget, SvgParseOptions { input = SvgInput.Readme }).failureOrNull()?.reason,
        )

        // 4. Readme blocks CSS backslash escapes (`\75rl(...)`), non-allowlisted CSS properties, and SMIL reference cycles,
        // while allowing valid `<rect id="r"><animate href="#r"/></rect>` self-target children.
        val cssEscapeAttack = """
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <rect width="20" height="20" fill="red">
                    <set attributeName="filter" to="\75rl('data:image/svg+xml,<svg xmlns=%22http://www.w3.org/2000/svg%22/>#f')" dur="1s"/>
                </rect>
            </svg>
        """.trimIndent()
        assertEquals(
            SvgFailureReason.InvalidInput,
            parseSvgDocumentResult(cssEscapeAttack, SvgParseOptions { input = SvgInput.Readme }).failureOrNull()?.reason,
        )

        val nonAllowlistedCssProp = """
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <rect width="20" height="20" fill="red">
                    <set attributeName="offset-path" to="path('M 0 0 L 10 10')" dur="1s"/>
                </rect>
            </svg>
        """.trimIndent()
        assertEquals(
            SvgFailureReason.InvalidInput,
            parseSvgDocumentResult(nonAllowlistedCssProp, SvgParseOptions { input = SvgInput.Readme }).failureOrNull()?.reason,
        )

        val cyclicSmilPaint = """
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <defs><pattern id="p" width="10" height="10"><use href="#r"/></pattern></defs>
                <rect id="r" width="10" height="10"/>
                <set href="#r" attributeName="fill" to="url(#p)" dur="1s"/>
            </svg>
        """.trimIndent()
        assertEquals(
            SvgFailureReason.InvalidInput,
            parseSvgDocumentResult(cyclicSmilPaint, SvgParseOptions { input = SvgInput.Readme }).failureOrNull()?.reason,
        )

        val validSelfChild = """
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="20">
                <rect id="box" x="0" y="0" width="10" height="20" fill="#ff0000">
                    <animate href="#box" attributeName="x" from="0" to="20" dur="1s" fill="freeze"/>
                </rect>
            </svg>
        """.trimIndent()
        val selfDoc = assertNotNull(parseSvgDocument(validSelfChild, SvgParseOptions { input = SvgInput.Readme }))
        val selfEnd = assertNotNull(selfDoc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1000L })).bitmap.toPixelMap()
        assertEquals(Color.Red, selfEnd[25, 10])
    }

    @Test
    fun smilOpenEventEndAllowsIntervalToStartAndStopsOnEvent() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="20">
                <rect id="btn" x="0" y="0" width="20" height="20" fill="#ff0000">
                    <set attributeName="fill" to="#00ff00" begin="mouseover" end="mouseout"/>
                </rect>
            </svg>
        """.trimIndent()))
        val controller = SvgAnimationController(doc)
        controller.advance(0L)
        fun pixel() = assertNotNull(doc.render(controller.renderOptions(SvgRenderOptions { maxRasterScale = 1f })))
            .bitmap.toPixelMap()[10, 10]
        assertEquals(Color.Red, pixel())
        controller.pointerMove(10f, 10f)
        assertEquals(Color.Green, pixel(), "begin=mouseover end=mouseout must start before mouseout fires")
        controller.advance(200_000_000L)
        controller.pointerExit()
        assertEquals(Color.Red, pixel(), "mouseout must end the active <set> interval")
    }

    @Test
    fun smilClosedMotionFreezeMinMaxToAdditiveAndCssTransformOverride() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="80" viewBox="0 0 100 80">
                <rect id="closed" x="0" y="-2" width="10" height="4" fill="#ff0000">
                    <animateMotion path="M 20 20 H 40 V 40 H 20 Z" dur="1s" rotate="auto" fill="freeze"/>
                </rect>
                <rect id="toOnly" x="10" y="50" width="10" height="10" fill="#00ff00">
                    <animate attributeName="x" to="30" dur="1s" additive="sum" fill="freeze"/>
                </rect>
                <rect id="minHold" x="50" y="10" width="10" height="10" fill="#0000ff">
                    <animate attributeName="x" from="50" to="70" dur="0.5s" min="1s" fill="freeze"/>
                </rect>
                <rect id="cssOverride" x="50" y="50" width="10" height="10" fill="#ff00ff" style="transform: translate(30px, 0px)">
                    <animateTransform attributeName="transform" type="translate" from="0 0" to="10 0" dur="1s" additive="replace" fill="freeze"/>
                </rect>
                <rect id="kp" x="0" y="0" width="6" height="6" fill="#00ffff">
                    <animateMotion path="M 80 10 V 50" keyPoints="0.5" keyTimes="0" dur="1s" calcMode="paced" fill="freeze"/>
                </rect>
            </svg>
        """.trimIndent()))
        val end = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1000L })).bitmap.toPixelMap()
        // Closed path ends moving upward at (20, 20) with tangent -90deg (local +x -> -y): pixel (20, 15) is red, (25, 20) is clear.
        assertEquals(Color.Red, end[20, 15], "closed animateMotion fill=freeze must keep final segment tangent without wrapping")
        assertEquals(Color.Transparent, end[25, 20])
        // to-only animation ignores additive="sum": ends at x=30, not 40.
        assertEquals(Color.Green, end[35, 55])
        assertEquals(Color.Transparent, end[45, 55])
        // min > dur holds end value (x=70) at t=750ms instead of restarting.
        val hold = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 750L })).bitmap.toPixelMap()
        assertEquals(Color.Blue, hold[75, 15])
        // animateTransform additive="replace" overrides CSS transform (50+10=60, not 50+30+10=90).
        assertEquals(Color.Magenta, end[65, 55])
        assertEquals(Color.Transparent, end[95, 55])
        // Single-entry keyPoints="0.5" on vertical line y=10..50 sits at (80, 30).
        assertEquals(Color.Cyan, end[83, 33])
    }

    @Test
    fun smilCompressedArcPathMorphFiniteBoundedRepeatInlineStyleBaseAndPxUnitless() = svgRasterTest {
        // 1. Compressed SVG arc flags (0120 -> large=0, sweep=1, x=20) parse and morph smoothly; garbage is rejected.
        val cmds = assertNotNull(parseNormalizedSvgPathCommands("M 0 10 A 10 10 0 0120 10 Z"))
        assertEquals(3, cmds.size)
        assertEquals('A', cmds[1].verb)
        assertEquals(0.0, cmds[1].args[3])
        assertEquals(1.0, cmds[1].args[4])
        assertEquals(20.0, cmds[1].args[5])
        assertEquals(10.0, cmds[1].args[6])
        assertEquals(null, parseNormalizedSvgPathCommands("M 0 0 X 10 10"))
        assertEquals(null, parseNormalizedSvgPathCommands("M 0 0 A 10 10 0 2 1 20 0"))

        // 2. repeatCount="indefinite" bounded by finite end="2s" reports finite duration 2000ms.
        val boundedDoc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="60" height="40">
                <rect id="r" x="10" y="0" width="10" height="20" fill="#ff0000" style="fill: #0000ff">
                    <animate attributeName="x" from="10" to="30px" dur="1s" repeatCount="indefinite" end="2s" fill="freeze"/>
                    <animate attributeName="fill" to="#00ff00" dur="1s" fill="freeze"/>
                </rect>
            </svg>
        """.trimIndent()))
        assertEquals(2000L, boundedDoc.animationDurationMillis)
        // At t=500ms: unitless 10 -> 30px interpolates to x=20; inline style fill (#0000ff) beats XML attr (#ff0000) as to-only base -> midpoint blue/green.
        val mid = assertNotNull(boundedDoc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 500L })).bitmap.toPixelMap()
        val p = mid[25, 10]
        assertTrue(p.red < 0.05f && p.green in 0.45f..0.55f && p.blue in 0.45f..0.55f)
    }
}
