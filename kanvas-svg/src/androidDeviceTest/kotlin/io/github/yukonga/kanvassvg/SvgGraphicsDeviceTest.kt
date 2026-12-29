package io.github.yukonga.kanvassvg

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.asAndroidBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SvgGraphicsDeviceTest {
    @Test
    fun rotatedInstancesUseTightGeometryForBoundingBoxClips() {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="100">
                <defs>
                    <circle id="disc" cx="50" cy="50" r="40" transform="rotate(45 50 50)"/>
                    <clipPath id="quarter" clipPathUnits="objectBoundingBox"><rect width=".25" height="1"/></clipPath>
                </defs>
                <use id="u" href="#disc" fill="red" clip-path="url(#quarter)"/>
            </svg>
        """.trimIndent()).getOrThrow()
        val bounds = checkNotNull(doc.measureElementBounds("u"))
        assertEquals(10f, bounds.minX, .0001f)
        assertEquals(80f, bounds.width, .0001f)
        assertEquals("u", doc.hitTest(25f, 50f)?.elementId)
        assertNull(doc.hitTest(31f, 50f))
        val pixels = doc.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.asAndroidBitmap()
        assertEquals(0xffff0000.toInt(), pixels.getPixel(25, 50))
        assertEquals(0, pixels.getPixel(31, 50))
    }

    @Test
    fun cachedFillRejectionStillTestsTheStrokeAndReusesOnlyLocalBounds() {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="90" height="40">
              <defs><path id="p" d="M0 20 Q10 -20 20 20 Z"/></defs>
              <use id="left" href="#p" x="4" y="8" fill="red"/>
              <use id="right" href="#p" transform="translate(36 8) scale(2 1)" fill="blue" stroke="lime" stroke-width="6"/>
            </svg>
        """.trimIndent()).getOrThrow()
        repeat(2) {
            assertNull(doc.hitTestResult(6f, 10f).getOrThrow())
            assertEquals("right", doc.hitTestResult(56f, 30f).getOrThrow()?.elementId)
            assertEquals(SvgRect(36f, 8f, 40f, 20f), doc.measureElementBounds("right"))
            assertEquals(SvgRect(4f, 8f, 20f, 20f), doc.measureElementBounds("left"))
            val pixels = doc.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.asAndroidBitmap()
            try {
                assertEquals(Color.RED, pixels.getPixel(14, 18))
                assertEquals(Color.BLUE, pixels.getPixel(56, 18))
                assertEquals(Color.GREEN, pixels.getPixel(56, 30))
            } finally {
                pixels.recycle()
            }
        }
    }

    @Test
    fun groupMeasurementComposesTransformsBeforeBoundingCurvesAndLines() {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="100">
                <g id="outer" transform="matrix(1 0 1 1 0 0)">
                    <g transform="matrix(1 0 -1 1 0 0)"><path d="M10 20Q20 -20 30 20Z"/></g>
                </g>
                <path id="line" transform="matrix(1 0 -1 1 12 0)" d="M0 0L40 40"/>
                <path id="cubic" d="M10 40C10 0 50 0 50 40Z"/>
            </svg>
        """.trimIndent()).getOrThrow()
        assertEquals(SvgRect(10f, 0f, 20f, 20f), doc.measureElementBounds("outer"))
        assertEquals(SvgRect(12f, 0f, 0f, 40f), doc.measureElementBounds("line"))
        assertEquals(SvgRect(10f, 10f, 40f, 30f), doc.measureElementBounds("cubic"))
    }

    @Test
    fun translucentLuminanceMultipliesMaskAndDestinationAlphaAcrossStrips() {
        val document = checkNotNull(parseSvgDocument("""
            <svg width="16" height="130">
              <mask id="light" maskUnits="userSpaceOnUse" x="0" y="0" width="16" height="130" opacity=".75">
                <rect width="16" height="64" fill="#339966" fill-opacity=".666667"/>
                <rect y="64" width="16" height="65" fill="#cc3366" fill-opacity=".333333"/>
              </mask>
              <g mask="url(#light)">
                <rect width="8" height="130" fill="blue"/>
                <rect x="8" width="8" height="130" fill="blue" fill-opacity=".5"/>
              </g>
            </svg>
        """.trimIndent()))
        val bitmap = document.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.asAndroidBitmap()
        try {
            for (row in intArrayOf(0, 63, 64, 127, 128, 129)) {
                // .75 × dot(premultiplied RGB, luminance weights) gives 64, 22 and 0.
                val alpha = when {
                    row < 64 -> 64
                    row < 129 -> 22
                    else -> 0
                }
                assertEquals("opaque destination at y=$row", if (alpha == 0) 0 else Color.argb(alpha, 0, 0, 255), bitmap.getPixel(4, row))
                assertEquals("translucent destination at y=$row", alpha / 2, Color.alpha(bitmap.getPixel(12, row)))
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun clippedLuminancePreservesFractionalCoverageUntilDestinationIn() {
        val document = checkNotNull(parseSvgDocument("""
            <svg width="16" height="32">
              <mask id="light" maskUnits="userSpaceOnUse" x="4" y="0" width="8" height="32" opacity=".75">
                <rect width="16" height="32" fill="#782d69" fill-opacity=".333333"/>
              </mask>
              <rect width="16" height="32" fill="lime"/>
              <g fill="blue" fill-opacity=".9">
                <rect width="16" height="8" mask="url(#light)"/>
                <rect width="16" height="8" y="8" mask-image="url(#light), none"/>
                <rect width="16" height="8" y="16" mask-image="none, url(#light)"/>
                <rect width="16" height="8" y="24" mask="url(#light) intersect, none"/>
              </g>
            </svg>
        """.trimIndent()))
        val bitmap = document.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.asAndroidBitmap()
        try {
            // Premultiplied RGB = (40, 15, 35). Coverage is 16.31925/255, not 16/255:
            // multiplying by the blue layer's alpha before rounding gives 15 rather than 14.
            for (y in intArrayOf(4, 12, 20)) {
                assertEquals(Color.rgb(0, 240, 15), bitmap.getPixel(8, y))
                assertEquals(Color.GREEN, bitmap.getPixel(3, y))
                assertEquals(Color.GREEN, bitmap.getPixel(12, y))
            }
            assertEquals(Color.GREEN, bitmap.getPixel(8, 28))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun maskStacksKeepFractionalColorThroughAllOperatorsAndMixedModes() {
        val deep = List(10) { "url(#light)" }.joinToString(",")
        val document = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="56" height="131">
              <mask id="light"><rect width="56" height="131" fill="#0f3663" fill-opacity=".333333"/></mask>
              <mask id="base"><rect width="56" height="131" fill="#cc3366"/></mask>
              <mask id="linear" color-interpolation="linearRGB"><rect width="56" height="131" fill="#cc3366"/></mask>
              <mask id="alpha" mask-type="alpha"><rect width="56" height="131" fill-opacity=".666667"/></mask>
              <rect width="56" height="131"/>
              <g fill="#339966" fill-opacity=".666667">
                <rect width="8" height="131" mask="url(#light) add, url(#base) subtract"/>
                <rect x="8" width="8" height="131" mask="url(#light) subtract, url(#base)"/>
                <rect x="16" width="8" height="131" mask="url(#light) intersect, url(#base)"/>
                <rect x="24" width="8" height="131" mask="url(#light) exclude, url(#base)"/>
                <rect x="32" width="8" height="131" mask="url(#light), url(#alpha) intersect, url(#base)"/>
                <rect x="40" width="8" height="131" mask="url(#light), url(#alpha) intersect, url(#linear)"/>
                <rect x="48" width="8" height="131" mask-image="$deep"/>
              </g>
            </svg>
        """.trimIndent()).getOrThrow()
        // CSS Masking §§7.8, 7.10.1: s = 16.3192/255, d = 87.21/255. Over black,
        // RGB is (34,102,68) times final coverage. Rounding s × d first gives blue 2, not 1.
        val expected = intArrayOf(0x0d271a, 0x010403, 0x010201, 0x0c2519, 0x091c13, 0x06110b, 0x103121)
        val pixels = document.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.asAndroidBitmap()
        try {
            for (i in expected.indices) {
                for (y in intArrayOf(0, 63, 64, 129, 130)) {
                    assertEquals("column $i at $y", Color.BLACK or expected[i], pixels.getPixel(4 + 8 * i, y))
                }
            }
        } finally {
            pixels.recycle()
        }
    }

    @Test
    fun directLinearLayerSamplesAtCanvasScaleAndKeepsLocalLinkBounds() {
        val document = parseSvgDocumentResult("""
            <svg width="1" height="1" color-interpolation="linearRGB">
              <rect width="1" height="1" fill="black"/>
              <a href="#white"><rect width=".5" height="1" fill="white"/></a>
            </svg>
        """.trimIndent()).getOrThrow()
        val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        try {
            val canvas = ComposeCanvas(android.graphics.Canvas(bitmap))
            canvas.scale(64f, 32f)
            val link = document.drawResult(canvas, Size(1f, 1f)).getOrThrow().single()
            assertEquals(SvgRect(0f, 0f, .5f, 1f), link.bounds)
            assertEquals(Color.WHITE, bitmap.getPixel(8, 16))
            assertEquals(Color.BLACK, bitmap.getPixel(56, 16))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun fractionalCoordinatesSurviveScalingAndAgreeWithHits() {
        val document = parseSvgDocumentResult("""
            <svg width="80" height="40" viewBox="0 0 1 1" preserveAspectRatio="none">
              <rect id="ink" x=".125" y=".25" width=".25" height=".5" fill="red"/>
            </svg>
        """.trimIndent()).getOrThrow()
        val bitmap = document.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.asAndroidBitmap()
        try {
            assertEquals(Color.RED, bitmap.getPixel(11, 11))
            assertEquals(Color.RED, bitmap.getPixel(28, 28))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(8, 20))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(31, 20))
            assertEquals("ink", document.hitTest(11f, 11f)?.elementId)
            assertNull(document.hitTest(31f, 20f))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun fillHitDistinguishesBothSidesOfSubpixelEdgesAndHoles() {
        val document = checkNotNull(parseSvgDocument("""
            <svg width="40" height="20">
              <rect id="box" x="1" y="1" width="9.125" height="9.125"/>
              <path id="ring" fill-rule="evenodd" d="M15 1H35V19H15Z M20 5H30V15H20Z"/>
            </svg>
        """.trimIndent()))
        assertEquals("box", document.hitTest(10.125f, 10.125f)?.elementId)
        assertNull(document.hitTest(10.126f, 10.125f))
        assertEquals("ring", document.hitTest(19.99f, 10f)?.elementId)
        assertNull(document.hitTest(20.01f, 10f))
        assertNull(document.hitTest(29.99f, 10f))
        assertEquals("ring", document.hitTest(30.01f, 10f)?.elementId)
        assertEquals("box", document.hitTest(10.12f, 10.12f)?.elementId)
    }

    @Test
    fun fillAndClipHitPrecisionFollowTheLayoutScale() {
        for ((scale, size) in listOf("1" to "40", "100000" to ".0004")) {
            val doc = parseSvgDocumentResult("""
                <svg width="80" height="40">
                  <clipPath id="tri"><path d="M0 0H${size}V${size}Z"/></clipPath>
                  <path id="fill" transform="scale($scale)" d="M0 0H${size}V${size}Z"/>
                  <rect id="clipped" transform="translate(40 0) scale($scale)" width="$size" height="$size" clip-path="url(#tri)"/>
                </svg>
            """.trimIndent()).getOrThrow()
            assertEquals("fill", doc.hitTest(30f, 10f)?.elementId)
            assertNull(doc.hitTest(10f, 30f))
            assertEquals("clipped", doc.hitTest(70f, 10f)?.elementId)
            assertNull(doc.hitTest(50f, 30f))
        }
    }

    @Test
    fun pointerTargetsRespectAncestorClipAndCollapsedStrokeCaps() {
        val document = parseSvgDocumentResult("""
            <svg width="100" height="50">
              <defs><clipPath id="half" clipPathUnits="objectBoundingBox"><rect width=".5" height="1"/></clipPath></defs>
              <rect id="back" width="100" height="50"/>
              <g transform="translate(10 5)" clip-path="url(#half)">
                <path id="front" d="M0 0H60V40H0Z"/>
              </g>
              <path id="dot" d="M80 20L80 20" stroke="blue" stroke-width="10" stroke-linecap="round"/>
            </svg>
        """.trimIndent()).getOrThrow()
        assertEquals("back", document.hitTest(55f, 15f)?.elementId)
        assertEquals("front", document.hitTest(25f, 15f)?.elementId)
        assertEquals("dot", document.hitTest(83f, 20f)?.elementId)
        assertEquals("back", document.hitTest(84f, 24f)?.elementId)
    }

    @Test
    fun equalRadiusGradientKeepsIndependentColorAndAlphaRampsInsideTheStrip() {
        val document = checkNotNull(parseSvgDocument("""
            <svg width="28" height="16">
              <radialGradient id="ink" gradientUnits="userSpaceOnUse" color-interpolation="linearRGB"
                  fx="4.5" fy="8.5" fr="4" cx="20.5" cy="8.5" r="4">
                <stop stop-color="red" stop-opacity=".25"/>
                <stop offset="1" stop-color="blue" stop-opacity=".75"/>
              </radialGradient>
              <rect width="28" height="16" fill="url(#ink)"/>
            </svg>
        """.trimIndent()))
        val bitmap = checkNotNull(document.render(SvgRenderOptions { maxRasterScale = 1f })).bitmap.asAndroidBitmap()
        try {
            // Equal radii make a strip. At (8.5, 8.5) the later intersection is t=.5:
            // 50% linear red and blue encode as sRGB 188; opacity interpolates independently.
            val middle = bitmap.getPixel(8, 8)
            assertTrue("ARGB ${middle.toUInt().toString(16)}", Color.red(middle) in 187..189 &&
                Color.green(middle) == 0 && Color.blue(middle) in 187..189 && Color.alpha(middle) in 127..128)
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(8, 2))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(8, 14))
        } finally {
            bitmap.recycle()
        }
    }
}
