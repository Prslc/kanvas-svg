package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SvgCssAnimationTest {
    private fun ParsedSvgDocument.pixels(timeMillis: Long) =
        assertNotNull(render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = timeMillis })).bitmap.toPixelMap()

    @Test
    fun keyframesInterpolateTransformAndColorWithLinearTiming() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="20">
                <style>
                    @keyframes slide {
                        from { transform: translate(0px, 0px); fill: #ff0000; }
                        to { transform: translate(60px, 0px); fill: #0000ff; }
                    }
                    rect { animation: slide 1s linear forwards; }
                </style>
                <rect x="10" y="0" width="20" height="20" fill="black"/>
            </svg>
        """.trimIndent()))
        assertTrue(doc.isAnimated)
        assertEquals(1000L, doc.animationDurationMillis)

        val start = doc.pixels(0L)
        assertEquals(Color.Red, start[20, 10])
        assertEquals(Color.Transparent, start[50, 10])

        // Halfway: translateX(30px) -> covers 40..60; premultiplied midpoint of red and blue.
        val mid = doc.pixels(500L)
        assertEquals(Color.Transparent, mid[20, 10])
        val midColor = mid[50, 10]
        assertTrue(midColor.red in 0.45f..0.55f && midColor.blue in 0.45f..0.55f && midColor.green == 0f)

        // fill-mode: forwards keeps the final frame.
        val end = doc.pixels(2000L)
        assertEquals(Color.Blue, end[80, 10])
        assertEquals(Color.Transparent, end[50, 10])
    }

    @Test
    fun fillModeDelayDirectionAndImportantFollowTheCascade() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="60" height="10">
                <style>
                    @keyframes grow { from { width: 10px } to { width: 50px } }
                    @keyframes tint { from { fill: #00ff00 } to { fill: #00ff00 } }
                    #a { animation: grow 1s linear 500ms; }
                    #b { animation: grow 1s linear 500ms backwards; }
                    #c { animation: grow 1s linear infinite alternate; }
                    #d { animation: tint 1s; fill: #0000ff !important; }
                </style>
                <rect id="a" y="0" width="20" height="2" fill="#ff0000"/>
                <rect id="b" y="2" width="20" height="2" fill="#ff0000"/>
                <rect id="c" y="4" width="20" height="2" fill="#ff0000"/>
                <rect id="d" y="6" width="20" height="4" fill="#ff0000"/>
            </svg>
        """.trimIndent()))
        assertTrue(doc.isAnimated)
        assertNull(doc.animationDurationMillis, "infinite iteration makes the timeline indefinite")

        // During the delay: fill-mode none keeps width 20; backwards applies the `from` width 10.
        val delayed = doc.pixels(250L)
        assertEquals(Color.Red, delayed[15, 1])
        assertEquals(Color.Transparent, delayed[15, 3])

        // Alternate direction: the second iteration runs backwards (t=1.5s -> width 30).
        val alternate = doc.pixels(1500L)
        assertEquals(Color.Red, alternate[25, 5])
        assertEquals(Color.Transparent, alternate[35, 5])

        // After the active interval without forwards, #a reverts to its base width.
        val after = doc.pixels(1600L)
        assertEquals(Color.Red, after[15, 1])
        assertEquals(Color.Transparent, after[25, 1])

        // Author !important beats the animation origin.
        assertEquals(Color.Blue, doc.pixels(500L)[5, 8])
    }

    @Test
    fun stepsTimingPerKeyframeEasingPathMorphAndPausedState() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="40">
                <style>
                    @keyframes jump { from { opacity: 0 } to { opacity: 1 } }
                    @keyframes morph {
                        from { d: path("M 0 20 H 10 V 30 H 0 Z"); }
                        to { d: path("M 0 20 H 40 V 30 H 0 Z"); }
                    }
                    #steps { animation: jump 1s steps(2, jump-end) forwards; }
                    #morph { animation: morph 1s linear forwards; }
                    #paused { animation: jump 1s linear forwards paused; }
                </style>
                <rect id="steps" width="10" height="10" fill="#ff0000"/>
                <path id="morph" d="M 0 20 H 10 V 30 H 0 Z" fill="#00ff00"/>
                <rect id="paused" x="20" width="10" height="10" fill="#0000ff"/>
            </svg>
        """.trimIndent()))
        // steps(2, jump-end): 0..499ms -> 0, 500..999ms -> 0.5
        assertEquals(0f, doc.pixels(400L)[5, 5].alpha)
        assertTrue(doc.pixels(600L)[5, 5].alpha in 0.45f..0.55f)
        assertEquals(Color.Red, doc.pixels(1500L)[5, 5])

        val morphed = doc.pixels(500L)
        assertEquals(Color.Green, morphed[20, 25])
        assertEquals(Color.Transparent, morphed[30, 25])

        // A paused animation holds its zero-time frame.
        assertEquals(0f, doc.pixels(800L)[25, 5].alpha)
    }

    @Test
    fun invalidKeyframesAndShorthandsLeaveStaticDocumentsUnchanged() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="10" height="10">
                <style>
                    @keyframes none { to { fill: blue } }
                    rect { animation: missing 1s; }
                </style>
                <rect width="10" height="10" fill="#ff0000"/>
            </svg>
        """.trimIndent()))
        assertFalse(doc.isAnimated)
        assertEquals(0L, doc.animationDurationMillis)
        assertEquals(Color.Red, doc.pixels(500L)[5, 5])
    }

    @Test
    fun zeroDurationInfiniteForwardsAndReverseStepsDoNotCrashOrInvertBeforeFlag() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="20">
                <style>
                    @keyframes tint { from { fill: #ff0000; } to { fill: #0000ff; } }
                    @keyframes fade { from { opacity: 0; } to { opacity: 1; } }
                    #zero { animation: tint 0s infinite forwards; }
                    #rev { animation: fade 1s steps(2, jump-end) reverse; }
                </style>
                <rect id="zero" x="0" y="0" width="20" height="20"/>
                <rect id="rev" x="20" y="0" width="20" height="20" fill="#ff0000"/>
            </svg>
        """.trimIndent()))
        // 0s infinite forwards must not throw NaN rounding exception and settles at `to` (#0000ff).
        assertEquals(Color.Blue, doc.pixels(100L)[10, 10])
        // Active phase reverse steps(2, jump-end): at t=0s directedProgress=1.0 -> opacity=1.0; at t=500ms directedProgress=0.5 -> opacity=0.5.
        assertEquals(1f, doc.pixels(0L)[30, 10].alpha)
        assertTrue(doc.pixels(500L)[30, 10].alpha in 0.45f..0.55f)
    }

    @Test
    fun keyframesIgnoreImportantHonorLayersSubstituteVarsAndPausedIsNotAnimated() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="80" height="20" viewBox="0 0 80 20">
                <style>
                    @layer base, theme;
                    @layer theme {
                        @keyframes paint {
                            from { fill: #0000ff; fill: #ff0000 !important; }
                            to { fill: var(--end-color); }
                        }
                    }
                    @layer base {
                        @keyframes paint {
                            from { fill: #ffff00; }
                            to { fill: #ffff00; }
                        }
                    }
                    @keyframes pctOpacity {
                        from { opacity: 50%; }
                        to { opacity: 1; }
                    }
                    @keyframes gray {
                        from { filter: grayscale(); }
                        to { filter: grayscale(0); }
                    }
                    #layered { --end-color: #00ff00; animation: paint 1s linear forwards; }
                    #op { fill: #ff0000; animation: pctOpacity 1s linear forwards; }
                    #filt { fill: #ff0000; animation: gray 1s linear forwards; }
                </style>
                <rect id="layered" x="0" y="0" width="20" height="20"/>
                <rect id="op" x="20" y="0" width="20" height="20"/>
                <rect id="filt" x="40" y="0" width="20" height="20"/>
            </svg>
        """.trimIndent()))
        // @layer theme beats @layer base even though base appears later; !important in keyframe is ignored; var() resolves.
        assertEquals(Color.Blue, doc.pixels(0L)[10, 10])
        assertEquals(Color.Green, doc.pixels(1000L)[10, 10])
        // opacity: 50% -> 1 interpolates smoothly (0.75 at midpoint).
        assertTrue(doc.pixels(500L)[30, 10].alpha in 0.72f..0.78f)
        // filter: grayscale() defaults to 1 (fully desaturated at t=0 -> r == g == b), then returns to red at t=1000ms.
        val gray0 = doc.pixels(0L)[50, 10]
        assertTrue(kotlin.math.abs(gray0.red - gray0.green) < 0.02f && kotlin.math.abs(gray0.green - gray0.blue) < 0.02f)
        assertEquals(Color.Red, doc.pixels(1000L)[50, 10])

        val pausedDoc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <style>
                    @keyframes move { to { opacity: 0; } }
                    rect { animation: move 1s paused; }
                </style>
                <rect width="20" height="20" fill="#ff0000"/>
            </svg>
        """.trimIndent()))
        assertFalse(pausedDoc.isAnimated, "paused CSS animation should not report isAnimated=true")

        // Compressed SVG arc flags inside CSS `d: path(...)` morph cleanly at midpoint.
        val morphed = assertNotNull(interpolateSvgPathDataStrings("M 0 10 A 10 10 0 0120 10 Z", "M 0 10 A 20 20 0 0140 10 Z", 0.5))
        assertTrue(morphed.contains("A 15 15 0 0 1 30 10"), "Expected compressed arc midpoint, got: $morphed")
    }
}
