package io.github.yukonga.kanvassvg

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import io.github.yukonga.kanvassvg.graphics.Bitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SvgPerformanceCacheParityTest {

    @Test
    fun staticPathCacheIsolatesFillRulesAndDegenerateRoundCaps() = svgRasterTest {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="96" height="32" viewBox="0 0 96 32">
              <defs>
                <path id="donut" d="M2 2 H30 V30 H2 Z M10 10 H22 V22 H10 Z"/>
              </defs>
              <use href="#donut" fill="#ff0000" fill-rule="nonzero"/>
              <use href="#donut" x="32" fill="#00ff00" fill-rule="evenodd"/>
              <path d="M80 16 L80 16" stroke="#0000ff" stroke-width="10" stroke-linecap="round"/>
            </svg>
        """.trimIndent().encodeToByteArray()

        val document = assertNotNull(parseSvgDocument(svg))
        repeat(2) { iteration ->
            if (iteration == 1) document.clearCache()
            val pixels = assertNotNull(
                document.render(SvgRenderOptions { maxRasterScale = 1f }),
            ).bitmap.toPixelMap()
            // nonzero fills the inner square; evenodd leaves the inner square transparent.
            assertEquals(Color.Red, pixels[16, 16])
            assertEquals(0, pixels[48, 16].toArgb())
            assertEquals(Color.Green, pixels[36, 16])
            // Zero-length subpath with round cap still paints its circular dot.
            assertEquals(Color.Blue, pixels[80, 16])
        }
    }

    @Test
    fun sharedGeometryRetainsLocalExtremaStrokeHitsAndInstancePaint() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="84" height="40">
              <defs><path id="arch" d="M0 20 Q10 -20 20 20 Z"/></defs>
              <a href="#first"><use id="first" href="#arch" x="4" y="8" color="red" fill="currentColor"/></a>
              <use id="second" href="#arch" transform="translate(36 8) scale(2 1)" color="blue" fill="currentColor" stroke="lime" stroke-width="6"/>
            </svg>
        """.trimIndent()).getOrThrow()
        repeat(2) {
            // Within the control hull but outside the fill, then outside the fill box but inside the stroke.
            assertEquals(null, doc.hitTestResult(6f, 10f).getOrThrow())
            assertEquals("second", doc.hitTestResult(56f, 30f).getOrThrow()?.elementId)
            assertEquals(SvgRect(36f, 8f, 40f, 20f), doc.measureElementBounds("second"))
            assertEquals(SvgRect(4f, 8f, 20f, 20f), doc.measureElementBounds("first"))
            val image = doc.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow()
            val pixels = image.bitmap.toPixelMap()
            assertEquals(Color.Red, pixels[14, 18])
            assertEquals(Color.Blue, pixels[56, 18])
            assertEquals(Color.Green, pixels[56, 30])
            assertEquals("#first", image.hitTest(14f, 18f)?.href)
            assertEquals("first", doc.hitTest(14f, 18f)?.elementId)
        }
    }

    @Test
    fun compiledStyleSheetCacheRespectsDarkModeViewportMediaAndHasSelector() = svgRasterTest {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="100%" height="100%" viewBox="0 0 60 30">
              <style>
                #bg { fill: #ffffff; }
                @media (prefers-color-scheme: dark) {
                  #bg { fill: #000000; }
                }
                @media (min-width: 100px) {
                  #box { fill: #00ff00; }
                }
                g:has(> .flag) > #hasTarget { fill: #0000ff; }
              </style>
              <rect id="bg" width="60" height="30"/>
              <rect id="box" x="4" y="4" width="20" height="20" fill="#ff0000"/>
              <g>
                <rect class="flag" x="0" y="0" width="1" height="1" fill="none"/>
                <rect id="hasTarget" x="34" y="4" width="20" height="20" fill="#ff0000"/>
              </g>
            </svg>
        """.trimIndent().encodeToByteArray()

        val document = assertNotNull(parseSvgDocument(svg))

        val lightSmall = assertNotNull(
            document.render(SvgRenderOptions { darkMode = false; viewport = SvgSize(60, 30); maxRasterScale = 1f }),
        ).bitmap.toPixelMap()
        assertEquals(0xffffffff.toInt(), lightSmall[2, 2].toArgb())
        assertEquals(0xffff0000.toInt(), lightSmall[14, 14].toArgb())
        assertEquals(0xff0000ff.toInt(), lightSmall[44, 14].toArgb())

        val darkLarge = assertNotNull(
            document.render(SvgRenderOptions { darkMode = true; viewport = SvgSize(120, 60); maxRasterScale = 1f }),
        ).bitmap.toPixelMap()
        assertEquals(0xff000000.toInt(), darkLarge[2, 2].toArgb())
        assertEquals(0xff00ff00.toInt(), darkLarge[28, 28].toArgb())
        assertEquals(0xff0000ff.toInt(), darkLarge[88, 28].toArgb())
    }

    @Test
    fun rotatedFilteredGroupAndAsciiTextFastPathProduceExpectedPixels() = svgRasterTest {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="96" height="96" viewBox="0 0 96 96">
              <defs>
                <filter id="blur" x="-30%" y="-30%" width="160%" height="160%">
                  <feGaussianBlur stdDeviation="2"/>
                </filter>
              </defs>
              <g transform="rotate(45 48 48)" filter="url(#blur)">
                <rect x="28" y="28" width="40" height="40" fill="#ff0000"/>
              </g>
              <text x="8" y="88" font-family="sans-serif" font-size="14" font-weight="600" fill="#00ff00">Fast Text</text>
            </svg>
        """.trimIndent().encodeToByteArray()

        val document = assertNotNull(parseSvgDocument(svg))
        val target = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        try {
            assertIs<SvgResult.Success<List<SvgLinkRegion>>>(
                document.drawResult(target.newCanvas().asComposeCanvas(), Size(96f, 96f)),
            )
            val pixels = target.asImageBitmap().toPixelMap()
            // Rotated blurred red square center stays solidly red.
            val center = pixels[48, 48].toArgb()
            assertEquals(0xff, (center ushr 16) and 0xff)
            assertTrue(((center ushr 24) and 0xff) > 240)
            // Green text renders visible pixels in the bottom band.
            var greenPixels = 0
            for (y in 72 until 94) {
                for (x in 4 until 92) {
                    val argb = pixels[x, y].toArgb()
                    if (((argb ushr 8) and 0xff) > 128 && ((argb ushr 24) and 0xff) > 128) greenPixels++
                }
            }
            assertTrue(greenPixels > 20, "Expected rendered ASCII text pixels, got $greenPixels")
        } finally {
            target.recycle()
        }
    }

    @Test
    fun detachedSubtreeHostRetainsInheritedPropertiesAndMediaCacheRespectsDpi() = svgRasterTest {
        // Detached paint-server subtree inside an otherwise-empty <g>: <g> must NOT drop its own inherited `color`.
        val detachedSvg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="32" height="32" viewBox="0 0 32 32">
              <g color="#00ff00">
                <unknownElement>
                  <linearGradient id="detachedGrad">
                    <stop offset="0" stop-color="currentColor"/>
                    <stop offset="1" stop-color="currentColor"/>
                  </linearGradient>
                </unknownElement>
              </g>
              <rect x="4" y="4" width="24" height="24" fill="url(#detachedGrad)"/>
            </svg>
        """.trimIndent().encodeToByteArray()

        val detachedDoc = assertNotNull(parseSvgDocument(detachedSvg))
        val detachedPixels = assertNotNull(
            detachedDoc.render(SvgRenderOptions { maxRasterScale = 1f }),
        ).bitmap.toPixelMap()
        assertEquals(Color.Green, detachedPixels[16, 16])

        // Physical-unit @media query depends on viewport DPI: same logical viewport with different DPI must not reuse stale sheet.
        val dpiSvg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="100%" height="100%" viewBox="0 0 200 40">
              <style>
                #box { fill: #ff0000; }
                @media (min-width: 2in) {
                  #box { fill: #0000ff; }
                }
              </style>
              <rect id="box" width="200" height="40"/>
            </svg>
        """.trimIndent().encodeToByteArray()

        val dpiDoc = assertNotNull(parseSvgDocument(dpiSvg))
        // At 96 dpi, 2in = 192px <= 200px -> matches (blue).
        val dpi96 = assertNotNull(
            dpiDoc.render(SvgRenderOptions { viewport = SvgSize(200, 40); renderDpi = 96f; maxRasterScale = 1f }),
        ).bitmap.toPixelMap()
        assertEquals(Color.Blue, dpi96[100, 20])

        // At 120 dpi, 2in = 240px > 200px -> does not match (red).
        val dpi120 = assertNotNull(
            dpiDoc.render(SvgRenderOptions { viewport = SvgSize(200, 40); renderDpi = 120f; maxRasterScale = 1f }),
        ).bitmap.toPixelMap()
        assertEquals(Color.Red, dpi120[100, 20])
    }
}
