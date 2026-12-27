package io.github.yukonga.kanvassvg

import android.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import android.graphics.Bitmap as AndroidBitmap
import androidx.compose.ui.graphics.Canvas as ComposeCanvas

class SvgDynamicAnimationDeviceTest {

    @Test
    fun androidPathMeasureHandlesClosedMotionFreezeAndCssCircleTwelveOClock() {
        val doc = requireNotNull(
            parseSvgDocument(
                """
                <svg xmlns="http://www.w3.org/2000/svg" width="100" height="100" viewBox="0 0 100 100">
                    <rect id="closed" x="0" y="-2" width="10" height="4" fill="#ff0000">
                        <animateMotion path="M 20 20 H 40 V 40 H 20 Z" dur="1s" rotate="auto" fill="freeze"/>
                    </rect>
                    <rect id="c0" x="0" y="0" width="10" height="10" fill="#00ff00"
                          style="offset-path: circle(20px at 50px 70px); offset-distance: 0%; offset-anchor: 5px 5px; offset-rotate: 0deg"/>
                    <rect id="c25" x="0" y="0" width="10" height="10" fill="#0000ff"
                          style="offset-path: circle(20px at 50px 70px); offset-distance: 25%; offset-anchor: 5px 5px; offset-rotate: 0deg"/>
                </svg>
                """.trimIndent(),
            ),
        )
        val bmp = requireNotNull(doc.render(SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = 1000L })).bitmap.asAndroidBitmap()
        // Closed path ends moving upward at (20, 20) with tangent -90deg (local +x -> -y): pixel (20, 15) is red, (25, 20) is transparent.
        assertEquals(Color.RED, bmp.getPixel(20, 15))
        assertEquals(Color.TRANSPARENT, bmp.getPixel(25, 20))
        // circle() 0% starts at 12 o'clock (50, 50) and 25% clockwise is 3 o'clock (70, 70).
        assertEquals(Color.GREEN, bmp.getPixel(50, 50))
        assertEquals(Color.BLUE, bmp.getPixel(70, 70))
    }

    @Test
    fun androidRegionPathContainsHandlesEvenOddHolesLargeCoordsAndOverflowClip() {
        val doc = requireNotNull(
            parseSvgDocument(
                """
                <svg xmlns="http://www.w3.org/2000/svg" width="100" height="60" viewBox="0 0 100 60">
                    <path id="donut" fill="#ff0000" fill-rule="evenodd"
                          d="M 5 5 H 35 V 35 H 5 Z M 15 15 H 25 V 25 H 15 Z"/>
                    <svg x="40" y="5" width="20" height="20" overflow="hidden">
                        <rect id="clipped" x="0" y="0" width="40" height="20" fill="#00ff00"/>
                    </svg>
                    <g transform="translate(-49925 -49985)">
                        <rect id="hugeCoord" x="50000" y="50000" width="20" height="20" fill="#0000ff"/>
                    </g>
                    <path id="strokeOnly" d="M 10 50 H 90" fill="none" stroke="#ff00ff" stroke-width="6" pointer-events="stroke"/>
                </svg>
                """.trimIndent(),
            ),
        )
        // Even-odd hole misses at center (20, 20) and hits rim (10, 20).
        assertEquals("donut", doc.hitTest(10f, 20f)?.elementId)
        assertNull(doc.hitTest(20f, 20f))
        // Nested <svg overflow="hidden"> clips hit outside [40, 60].
        assertEquals("clipped", doc.hitTest(50f, 15f)?.elementId)
        assertNull(doc.hitTest(65f, 15f))
        // Large untransformed local coordinates (50000, 50000) hit cleanly without Region coordinate overflow.
        assertEquals("hugeCoord", doc.hitTest(85f, 25f)?.elementId)
        assertNull(doc.hitTest(70f, 25f))
        // Stroke-only outline hits on stroke and misses outside.
        assertEquals("strokeOnly", doc.hitTest(50f, 50f)?.elementId)
        assertNull(doc.hitTest(50f, 42f))
    }

    @Test
    fun androidAnimatedSvgPainterCssKeyframesTransitionsAndSmilEventsWorkEndToEnd() {
        val doc = requireNotNull(
            parseSvgDocument(
                """
                <svg xmlns="http://www.w3.org/2000/svg" width="80" height="40" viewBox="0 0 80 40">
                    <style>
                        @keyframes slide { from { transform: translateX(0px); } to { transform: translateX(20px); } }
                        #mover { animation: slide 1s linear forwards; }
                        #btn { fill: #ff0000; transition: fill 0.5s linear; }
                        #btn:hover { fill: #0000ff; }
                    </style>
                    <rect id="mover" x="0" y="0" width="10" height="20" fill="#00ff00"/>
                    <rect id="btn" x="40" y="0" width="20" height="20"/>
                    <rect id="target" x="40" y="20" width="20" height="20" fill="#ff0000">
                        <set attributeName="fill" to="#00ff00" begin="btn.click" dur="1s"/>
                    </rect>
                </svg>
                """.trimIndent(),
            ),
        )
        val controller = SvgAnimationController(doc)
        val painter = AnimatedSvgPainter(controller)
        fun drawFrame(): AndroidBitmap {
            val out = AndroidBitmap.createBitmap(80, 40, AndroidBitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(
                density = Density(1f),
                layoutDirection = LayoutDirection.Ltr,
                canvas = ComposeCanvas(out.asImageBitmap()),
                size = Size(80f, 40f),
            ) {
                with(painter) { draw(size) }
            }
            return out
        }

        // t=0: mover at [0,10], btn red, target red.
        val f0 = drawFrame()
        assertEquals(Color.GREEN, f0.getPixel(5, 10))
        assertEquals(Color.RED, f0.getPixel(50, 10))
        assertEquals(Color.RED, f0.getPixel(50, 30))

        // Hover + click btn, advance 500ms: mover at [10,20], btn transitioned to blue, target set to green.
        controller.advance(0L)
        controller.pointerMove(50f, 10f)
        controller.pointerDown(50f, 10f)
        controller.pointerUp(50f, 10f)
        controller.advance(500_000_000L)
        val fMid = drawFrame()
        assertEquals(Color.TRANSPARENT, fMid.getPixel(5, 10))
        assertEquals(Color.GREEN, fMid.getPixel(15, 10))
        assertEquals(Color.BLUE, fMid.getPixel(50, 10))
        assertEquals(Color.GREEN, fMid.getPixel(50, 30))

        // Advance past 1.5s: animations finish and needsFrames drops to false.
        controller.advance(1_600_000_000L)
        assertFalse(controller.needsFrames)
        assertTrue(doc.isAnimated && doc.isInteractive)
    }
}
