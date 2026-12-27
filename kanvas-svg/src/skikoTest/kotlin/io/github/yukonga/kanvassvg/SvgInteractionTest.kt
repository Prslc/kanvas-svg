package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SvgInteractionTest {
    private val frame = 16_000_000L

    @Test
    fun hitTestFollowsPointerEventsGeometryAndPaintOrder() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="40">
                <g id="group">
                    <circle id="ring" cx="20" cy="20" r="15" fill="none" stroke="black" stroke-width="4"/>
                    <rect id="hidden" x="40" y="0" width="20" height="40" fill="red" visibility="hidden"/>
                    <rect id="hiddenAll" x="60" y="0" width="20" height="40" fill="red" visibility="hidden" pointer-events="all"/>
                    <rect id="ghost" x="80" y="0" width="20" height="40" fill="none" pointer-events="visibleFill"/>
                </g>
                <rect id="top" x="35" y="15" width="10" height="10" fill="blue" transform="rotate(45 40 20)"/>
            </svg>
        """.trimIndent()))
        // A ring with fill="none" is hit on its stroke only.
        assertEquals(listOf("ring", "group"), doc.hitTest(20f, 5f)?.elementIds)
        assertNull(doc.hitTest(20f, 20f))
        // visibility="hidden" blocks visiblePainted but not `all`.
        assertNull(doc.hitTest(55f, 35f))
        assertEquals("hiddenAll", doc.hitTest(70f, 35f)?.elementId)
        // visibleFill hits the unpainted interior.
        assertEquals("ghost", doc.hitTest(90f, 20f)?.elementId)
        // The rotated square is tested in its transformed geometry and wins as the topmost element.
        assertEquals("top", doc.hitTest(40f, 13f)?.elementId)
        // Inside the unrotated square's box but outside the rotated diamond (|dx| + |dy| = 8 > 7.07).
        assertNull(doc.hitTest(44f, 16f))
        assertFalse(doc.isInteractive)
    }

    @Test
    fun hoverSelectorsAndTransitionsAnimateOnTheInteractionClock() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="20">
                <style>
                    #button { fill: #ff0000; transition: fill 1s linear; }
                    #button:hover { fill: #0000ff; }
                    #button:active { stroke: #00ff00; stroke-width: 4px; }
                </style>
                <rect id="button" x="5" y="5" width="20" height="10"/>
            </svg>
        """.trimIndent()))
        assertTrue(doc.isInteractive)
        assertFalse(doc.isAnimated)
        val controller = SvgAnimationController(doc)
        controller.advance(0L)
        fun pixel(x: Int, y: Int) = assertNotNull(doc.render(controller.renderOptions(SvgRenderOptions { maxRasterScale = 1f })))
            .bitmap.toPixelMap()[x, y]

        controller.pointerMove(10f, 10f)
        assertTrue(controller.needsFrames, "a running transition needs frames")
        assertEquals(Color.Red, pixel(10, 10))
        controller.advance(500_000_000L)
        val mid = pixel(10, 10)
        assertTrue(mid.red in 0.45f..0.55f && mid.blue in 0.45f..0.55f)
        controller.advance(1_100_000_000L)
        assertEquals(Color.Blue, pixel(10, 10))
        assertFalse(controller.needsFrames)

        controller.pointerDown(10f, 10f)
        assertEquals(Color.Green, pixel(5, 10), ":active adds the stroke")
        controller.pointerUp(10f, 10f)
        controller.pointerExit()
        // Leaving starts the reverse transition from blue.
        controller.advance(1_100_000_000L + frame)
        assertTrue(pixel(10, 10).blue > 0.9f)
    }

    @Test
    fun smilEventTimingStartsOnClickAndControllerTimelinePlaysPausesAndSeeks() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="60" height="20">
                <rect id="button" x="0" y="0" width="10" height="20" fill="#000000"/>
                <rect id="bar" x="10" y="0" width="10" height="20" fill="#ff0000">
                    <animate attributeName="x" from="10" to="50" begin="button.click" dur="1s" fill="freeze"/>
                </rect>
            </svg>
        """.trimIndent()))
        assertTrue(doc.isInteractive)
        val controller = SvgAnimationController(doc)
        controller.advance(0L)
        fun pixels() = assertNotNull(doc.render(controller.renderOptions(SvgRenderOptions { maxRasterScale = 1f }))).bitmap.toPixelMap()

        // No click yet: the timeline has nothing scheduled.
        controller.advance(200_000_000L)
        assertEquals(200L, controller.currentTimeMillis)
        assertFalse(controller.needsFrames)
        assertEquals(Color.Red, pixels()[15, 10])

        controller.pointerDown(5f, 10f)
        controller.pointerUp(5f, 10f)
        assertTrue(controller.needsFrames)
        controller.advance(700_000_000L) // 500ms after the click
        assertEquals(Color.Red, pixels()[35, 10])
        assertEquals(Color.Transparent, pixels()[15, 10])

        controller.pause()
        controller.advance(800_000_000L)
        controller.advance(900_000_000L)
        assertEquals(700L, controller.currentTimeMillis, "a paused timeline does not advance")

        controller.play()
        controller.advance(1_000_000_000L)
        controller.advance(1_600_000_000L)
        assertEquals(1200L, controller.currentTimeMillis, "the timeline stops at the end of the clicked interval")
        assertFalse(controller.isPlaying)
        assertEquals(Color.Red, pixels()[55, 10])

        // Seeking before the click discards it.
        controller.seekTo(100L)
        assertEquals(Color.Red, pixels()[15, 10])

        // A second click after the previous interval auto-stopped resumes playback automatically.
        controller.seekTo(1200L)
        assertFalse(controller.isPlaying)
        controller.pointerDown(5f, 10f)
        controller.pointerUp(5f, 10f)
        assertTrue(controller.isPlaying)
        assertTrue(controller.needsFrames)
        controller.advance(2_000_000_000L) // anchors clock after auto-resume
        controller.advance(2_500_000_000L) // 500ms into second click
        assertEquals(Color.Red, pixels()[35, 10])
    }

    @Test
    fun nestedHoverSubMillisecondSpeedAndReadmeIsolationWork() = svgRasterTest {
        val nested = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <style>
                    #box {
                        fill: #ff0000;
                        &amp;:hover { fill: #0000ff; }
                    }
                </style>
                <rect id="box" width="20" height="20"/>
            </svg>
        """.trimIndent()))
        assertTrue(nested.isInteractive, "CSS Nesting &:hover must mark the document interactive")
        val nestedController = SvgAnimationController(nested)
        nestedController.pointerMove(10f, 10f)
        val hoverPixel = assertNotNull(nested.render(nestedController.renderOptions(SvgRenderOptions { maxRasterScale = 1f })))
            .bitmap.toPixelMap()[10, 10]
        assertEquals(Color.Blue, hoverPixel)

        // Sub-millisecond slow speed accumulates cleanly without freezing across 16ms frames.
        val anim = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <rect width="20" height="20" fill="#ff0000">
                    <animate attributeName="x" from="0" to="20" dur="10s"/>
                </rect>
            </svg>
        """.trimIndent()))
        val slow = SvgAnimationController(anim).apply { speed = 0.05f }
        slow.advance(0L)
        for (i in 1..100) slow.advance(i * 16_000_000L)
        assertEquals(80L, slow.currentTimeMillis)

        // SvgInput.Readme ignores interactionState even if supplied explicitly.
        val readme = assertNotNull(parseSvgDocument(
            """<svg xmlns="http://www.w3.org/2000/svg" width="20" height="20"><rect id="r" width="20" height="20" fill="#ff0000"/></svg>""",
            SvgParseOptions { input = SvgInput.Readme },
        ))
        assertFalse(readme.isInteractive)
        val readmePixel = assertNotNull(readme.render(SvgRenderOptions {
            maxRasterScale = 1f
            interactionState = nestedController.interactionState
        })).bitmap.toPixelMap()[10, 10]
        assertEquals(Color.Red, readmePixel)
    }
}
