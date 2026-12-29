package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class SvgMotionPathAndDynamicOptionsTest {

    @Test
    fun motionPathPositionsAndRotatesElementAlongCssPath() = svgRasterTest {
        // Horizontal path from (10, 20) -> (10, 50) (vertical downwards, tangent = +90deg).
        // A 12x4 horizontal bar centered via transform-box: fill-box; transform-origin: center
        // rotated by auto (+90deg) becomes a 4x12 vertical bar centered at (10, 35) -> x in [8..12], y in [29..41].
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="60">
                <rect x="0" y="0" width="12" height="4" fill="#ff0000"
                    style="transform-box: fill-box; transform-origin: center; offset-path: path('M 10 20 L 10 50'); offset-distance: 50%; offset-rotate: auto;"/>
            </svg>
        """.trimIndent()
        val raster = assertNotNull(renderSvgImage(svg, renderOptions = SvgRenderOptions { maxRasterScale = 1f }))
        val pixels = raster.bitmap.toPixelMap()
        assertEquals(Color.Red, pixels[10, 35])
        assertEquals(Color.Red, pixels[10, 30])
        assertEquals(Color.Red, pixels[10, 40])
        assertEquals(Color.Transparent, pixels[15, 35])
        assertEquals(Color.Transparent, pixels[5, 35])
    }

    @Test
    fun motionPathClosedLoopWrapsNegativeAndOver100PercentDistances() = svgRasterTest {
        // Closed square perimeter = 160 (40 per side): (10,10)->(50,10)->(50,50)->(10,50)->Z.
        // 125% wraps to 25% = distance 40 -> corner (50, 10).
        // -25% wraps to 75% = distance 120 -> corner (10, 50).
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="64" height="64">
                <rect width="6" height="6" fill="#ff0000"
                    style="transform-box: fill-box; transform-origin: center; offset-path: path('M 10 10 H 50 V 50 H 10 Z'); offset-distance: 125%; offset-rotate: 0deg;"/>
                <rect width="6" height="6" fill="#0000ff"
                    style="transform-box: fill-box; transform-origin: center; offset-path: path('M 10 10 H 50 V 50 H 10 Z'); offset-distance: -25%; offset-rotate: 0deg;"/>
            </svg>
        """.trimIndent()
        val pixels = assertNotNull(renderSvgImage(svg, renderOptions = SvgRenderOptions { maxRasterScale = 1f })).bitmap.toPixelMap()
        assertEquals(Color.Red, pixels[50, 10])
        assertEquals(Color.Blue, pixels[10, 50])
    }

    @Test
    fun motionPathSupportsUrlShapeReferenceAndPathLengthCalibration() = svgRasterTest {
        // Referenced path physical length = 80 (from x=10 to x=90 at y=20), author pathLength="40".
        // offset-distance: 20px with pathLength=40 maps to midpoint (50, 20).
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="40">
                <defs>
                    <path id="track" d="M 10 20 H 90" pathLength="40"/>
                </defs>
                <rect width="8" height="8" fill="#00ff00"
                    style="transform-box: fill-box; transform-origin: center; offset: url(#track) 20px 0deg;"/>
            </svg>
        """.trimIndent()
        val pixels = assertNotNull(renderSvgImage(svg, renderOptions = SvgRenderOptions { maxRasterScale = 1f })).bitmap.toPixelMap()
        assertEquals(Color.Green, pixels[50, 20])
        assertEquals(Color.Transparent, pixels[30, 20])
    }

    @Test
    fun motionPathSupportsRayAndOffsetShorthandWithAnchor() = svgRasterTest {
        // Viewport 60x60 -> center (30, 30), closest-side = 30.
        // ray(90deg closest-side) points RIGHT (+X), rayLength = 30.
        // offset-distance: 50% -> point (45, 30), tangent = 0deg.
        // `/ 0% 0%` sets offset-anchor to top-left (0, 0) of the 10x10 rect, placing rect at [45..55, 30..40].
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="60" height="60">
                <rect width="10" height="10" fill="#ff00ff"
                    style="transform-box: fill-box; offset: ray(90deg closest-side) 50% 0deg / 0% 0%;"/>
            </svg>
        """.trimIndent()
        val pixels = assertNotNull(renderSvgImage(svg, renderOptions = SvgRenderOptions { maxRasterScale = 1f })).bitmap.toPixelMap()
        assertEquals(Color.Magenta, pixels[50, 35])
        assertEquals(Color.Transparent, pixels[42, 35])
    }

    @Test
    fun motionPathComposesBetweenIndividualTransformsAndTransformProperty() = svgRasterTest {
        // CSS Transforms 2 §7: CTM = translate * rotate * scale * offset * transform.
        // offset places (0,0) at (20, 10) with 0deg; outer `translate: 15px 5px` shifts to (35, 15);
        // inner `transform: translate(0, 10)` shifts in local post-offset space to (35, 25).
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="60" height="50">
                <rect width="8" height="8" fill="#0000ff"
                    style="translate: 15px 5px; offset-path: path('M 20 10 H 40'); offset-distance: 0%; offset-rotate: 0deg; transform: translate(0px, 10px);"/>
            </svg>
        """.trimIndent()
        val pixels = assertNotNull(renderSvgImage(svg, renderOptions = SvgRenderOptions { maxRasterScale = 1f })).bitmap.toPixelMap()
        assertEquals(Color.Blue, pixels[39, 29])
        assertEquals(Color.Transparent, pixels[24, 14])
    }

    @Test
    fun renderOptionsInjectCssVariablesAndValidateInputs() = svgRasterTest {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="20" style="--tone: #ff0000">
                <style>
                    svg { --progress: 0%; }
                    #dot {
                        transform-box: fill-box;
                        transform-origin: center;
                        offset-path: path('M 6 10 H 34');
                        offset-distance: var(--progress);
                        offset-rotate: 0deg;
                        fill: var(--tone);
                    }
                </style>
                <rect id="dot" width="8" height="8"/>
            </svg>
        """.trimIndent()
        val doc = assertNotNull(parseSvgDocument(svg))
        assertFalse(doc.isAnimated)
        assertEquals(0L, doc.animationDurationMillis)

        // Default render uses inline --tone (#ff0000) and stylesheet --progress (0%) -> x=6
        val startPixels = assertNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f })).bitmap.toPixelMap()
        assertEquals(Color.Red, startPixels[6, 10])
        assertEquals(Color.Transparent, startPixels[34, 10])

        // Caller cssVariables override both stylesheet (:root/svg) and inline root custom properties, and strip CSS comments!
        val endOptions = SvgRenderOptions {
            maxRasterScale = 1f
            sampleTimeMillis = 250L
            cssVariables = mapOf(
                "--progress" to "/*mid*/ 100%",
                "--tone" to "#00ff00 /*green*/",
            )
        }
        val endPixels = assertNotNull(doc.render(endOptions)).bitmap.toPixelMap()
        assertEquals(Color.Green, endPixels[34, 10])
        assertEquals(Color.Transparent, endPixels[6, 10])

        // Readme mode ignores external cssVariables injection.
        val readmeSvg = """<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10"><rect width="10" height="10" fill="var(--tone, #0000ff)"/></svg>"""
        val readmeDoc = assertNotNull(parseSvgDocument(readmeSvg, SvgParseOptions { input = SvgInput.Readme }))
        val readmePixels = assertNotNull(readmeDoc.render(SvgRenderOptions {
            maxRasterScale = 1f
            cssVariables = mapOf("--tone" to "#ff0000")
        })).bitmap.toPixelMap()
        assertEquals(Color.Blue, readmePixels[5, 5])

        assertFailsWith<IllegalArgumentException> {
            SvgRenderOptions { sampleTimeMillis = -1L }
        }
        assertFailsWith<IllegalArgumentException> {
            SvgRenderOptions { cssVariables = mapOf("tone" to "red") }
        }
        assertFailsWith<IllegalArgumentException> {
            SvgRenderOptions { cssVariables = mapOf("--" to "red") }
        }
    }

    @Test
    fun motionPathCircleStartsAtTwelveOClockAndOnlyAnActivePathUsesOffsetPosition() = svgRasterTest {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="100" viewBox="0 0 100 100">
                <rect id="c0" x="0" y="0" width="10" height="10" fill="#ff0000"
                      style="offset-path: circle(20px at 50px 50px); offset-distance: 0%; offset-anchor: 5px 5px; offset-rotate: 0deg"/>
                <rect id="c25" x="0" y="0" width="10" height="10" fill="#00ff00"
                      style="offset-path: circle(20px at 50px 50px); offset-distance: 25%; offset-anchor: 5px 5px; offset-rotate: 0deg"/>
                <rect id="posOnly" x="0" y="0" width="10" height="10" fill="#0000ff"
                      style="offset-path: none; offset-position: 10px 80px; offset-anchor: 0px 0px"/>
                <rect id="ray" width="10" height="10" fill="lime"
                      style="offset-path: ray(90deg); offset-position: 30px 80px; offset-anchor: 0px 0px"/>
            </svg>
        """.trimIndent()
        val document = parseSvgDocumentResult(svg).getOrThrow()
        val pixels = document.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.toPixelMap()
        // circle() 0% is 12 o'clock: center (50, 30); 25% is 3 o'clock clockwise: center (70, 50).
        assertEquals(Color.Red, pixels[50, 30])
        assertEquals(Color.Green, pixels[70, 50])
        assertEquals(Color.Blue, pixels[5, 5])
        assertEquals(Color.Transparent, pixels[15, 85])
        assertEquals(Color.Green, pixels[35, 85])
        assertEquals("posOnly", document.hitTest(5f, 5f)?.elementId)
        assertEquals("ray", document.hitTest(35f, 85f)?.elementId)
        assertEquals(SvgRect(0f, 0f, 10f, 10f), document.measureElementBounds("posOnly"))
    }
}
