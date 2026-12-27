package io.github.yukonga.kanvassvg

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.asComposeColorFilter
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import io.github.yukonga.kanvassvg.graphics.Bitmap
import org.jetbrains.skia.BlendMode as SkBlendMode
import org.jetbrains.skia.ColorFilter as SkColorFilter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AnimatedSvgPainterTest {

    private fun drawPainter(
        painter: AnimatedSvgPainter,
        width: Int,
        height: Int,
        alpha: Float = 1f,
        colorFilter: ColorFilter? = null,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        CanvasDrawScope().draw(
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = bmp.newCanvas().asComposeCanvas(),
            size = Size(width.toFloat(), height.toFloat()),
        ) {
            with(painter) { draw(size, alpha = alpha, colorFilter = colorFilter) }
        }
        return bmp
    }

    @Test
    fun animatedSvgPainterDrawsControllerTimelineWithAlphaAndColorFilter() = svgRasterTest {
        val doc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="20" viewBox="0 0 40 20">
                <a href="https://example.com/move">
                    <rect x="0" y="0" width="10" height="20" fill="#ff0000">
                        <animate attributeName="x" from="0" to="30" dur="1s" fill="freeze"/>
                    </rect>
                </a>
            </svg>
        """.trimIndent()))
        val controller = SvgAnimationController(doc)
        val painter = AnimatedSvgPainter(controller)
        val samePainter = AnimatedSvgPainter(controller)
        val otherPainter = AnimatedSvgPainter(controller, SvgRenderOptions { darkMode = true })
        assertEquals(painter, samePainter)
        assertEquals(painter.hashCode(), samePainter.hashCode())
        assertNotEquals(painter, otherPainter)
        assertEquals(Size(40f, 20f), painter.intrinsicSize)

        // At t=0: rect is at x=[0, 10].
        val frame0 = drawPainter(painter, 40, 20).asImageBitmap().toPixelMap()
        assertEquals(Color.Red, frame0[5, 10])
        assertEquals(Color.Transparent, frame0[35, 10])
        assertEquals("https://example.com/move", painter.hitTest(5f, 10f)?.href)

        // Advance to t=500ms: rect moves to x=[15, 25].
        controller.advance(0L)
        controller.advance(500_000_000L)
        val frameMid = drawPainter(painter, 40, 20).asImageBitmap().toPixelMap()
        assertEquals(Color.Transparent, frameMid[5, 10])
        assertEquals(Color.Red, frameMid[20, 10])

        // Advance to t=1000ms: rect reaches x=[30, 40] and freezes; painter alpha + tint still work.
        controller.advance(1_000_000_000L)
        assertFalse(controller.needsFrames)
        val blueTint = assertNotNull(SkColorFilter.makeBlend(Color.Blue.toArgb(), SkBlendMode.SRC_IN)).asComposeColorFilter()
        val frameEnd = drawPainter(painter, 40, 20, alpha = 0.5f, colorFilter = blueTint).asImageBitmap().toPixelMap()
        val tinted = frameEnd[35, 10].toArgb()
        assertEquals(0, (tinted ushr 16) and 0xff)
        assertTrue(((tinted ushr 24) and 0xff) in 126..130)
        assertTrue((tinted and 0xff) >= 250)
    }

    @Test
    fun controllerSnapshotStateAndDerivedNeedsFramesNotifyCleanly() = svgRasterTest {
        val staticDoc = assertNotNull(parseSvgDocument(
            """<svg xmlns="http://www.w3.org/2000/svg" width="20" height="20"><rect width="20" height="20" fill="red"/></svg>""",
        ))
        val staticController = SvgAnimationController(staticDoc)
        assertFalse(staticController.needsFrames)

        val animatedDoc = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20">
                <rect width="10" height="20" fill="red">
                    <animate attributeName="x" from="0" to="10" dur="1s" fill="freeze"/>
                </rect>
            </svg>
        """.trimIndent()))
        val controller = SvgAnimationController(animatedDoc)
        val active = derivedStateOf { controller.needsFrames }
        assertTrue(active.value)

        // Resetting the frame clock avoids idle-gap jumps when resuming after stopping.
        controller.advance(0L)
        controller.advance(200_000_000L)
        assertEquals(200L, controller.currentTimeMillis)
        controller.resetFrameClock()
        controller.advance(5_000_000_000L) // anchors clock instead of jumping 4.8s
        assertEquals(200L, controller.currentTimeMillis)
        controller.advance(5_800_000_000L) // +800ms finishes the 1s animation
        Snapshot.sendApplyNotifications()
        assertEquals(1000L, controller.currentTimeMillis)
        assertFalse(active.value)

        // Playing again flips derived active back to true.
        controller.play()
        Snapshot.sendApplyNotifications()
        assertEquals(0L, controller.currentTimeMillis)
        assertTrue(active.value)
    }

    @Test
    fun pointerCoordinateMappingHandlesContentScaleAndAlignment() {
        val mapped = assertNotNull(
            mapPointerToSvgLayout(
                position = Offset(100f, 100f),
                containerSize = IntSize(200, 200),
                intrinsicSize = Size(100f, 50f),
                contentScale = ContentScale.Fit,
                alignment = Alignment.Center,
                layoutDirection = LayoutDirection.Ltr,
            ),
        )
        assertEquals(50f, mapped.x)
        assertEquals(25f, mapped.y)

        val topLeft = assertNotNull(
            mapPointerToSvgLayout(
                position = Offset(0f, 50f),
                containerSize = IntSize(200, 200),
                intrinsicSize = Size(100f, 50f),
                contentScale = ContentScale.Fit,
                alignment = Alignment.Center,
                layoutDirection = LayoutDirection.Ltr,
            ),
        )
        assertEquals(0f, topLeft.x)
        assertEquals(0f, topLeft.y)

        // Letterbox margin outside the fitted SVG returns null (must not leak out-of-bounds hits).
        val letterbox = mapPointerToSvgLayout(
            position = Offset(100f, 10f),
            containerSize = IntSize(200, 200),
            intrinsicSize = Size(100f, 50f),
            contentScale = ContentScale.Fit,
            alignment = Alignment.Center,
            layoutDirection = LayoutDirection.Ltr,
        )
        assertEquals(null, letterbox)
    }
}
