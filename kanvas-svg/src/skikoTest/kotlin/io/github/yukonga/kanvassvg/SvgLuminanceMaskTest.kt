package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SvgLuminanceMaskTest {
    @Test
    fun translatedMaskCompositesOverExistingPixelsAtTheDeviceOriginOfItsLayer() = svgRasterTest {
        val document = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="42" height="18">
                <mask id="light" maskUnits="userSpaceOnUse" x="2" y="0" width="12" height="8">
                    <rect x="2" width="6" height="8" fill="white" fill-opacity=".5"/>
                    <rect x="8" width="6" height="8" fill="white"/>
                </mask>
                <rect width="42" height="18" fill="lime"/>
                <g transform="translate(12 6)">
                    <rect width="20" height="8" fill="blue" mask="url(#light)"/>
                </g>
            </svg>
        """.trimIndent()).getOrThrow()
        val pixels = document.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.toPixelMap()
        assertEquals(0xff00ff00.toInt(), pixels[13, 10].toArgb())
        assertEquals(0xff007f80.toInt(), pixels[16, 10].toArgb())
        assertEquals(0xff0000ff.toInt(), pixels[21, 10].toArgb())
        assertEquals(0xff00ff00.toInt(), pixels[26, 10].toArgb())
        assertEquals(0xff00ff00.toInt(), pixels[21, 5].toArgb())
    }

    @Test
    fun transparentLayersPreserveFractionalLuminanceUntilDestinationIn() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="8">
                <mask id="light" opacity=".75">
                    <rect width="40" height="8" fill="#782d69" fill-opacity=".333333"/>
                </mask>
                <rect width="40" height="8" fill="lime"/>
                <g fill="blue" fill-opacity=".9">
                    <rect width="8" height="8" mask="url(#light)"/>
                    <rect x="8" width="8" height="8" mask-image="url(#light), none"/>
                    <rect x="16" width="8" height="8" mask="none exclude, url(#light)"/>
                    <rect x="24" width="8" height="8" mask="url(#light) intersect, none"/>
                    <rect x="32" width="8" height="8" fill="#e68c50" mask="url(#light) subtract, none"/>
                </g>
            </svg>
        """.trimIndent()).getOrThrow()
        val pixels = doc.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.toPixelMap()
        // Coverage 16.31925/255 scales the destination's premultiplied channels as well as alpha.
        for (x in listOf(4, 12, 20)) assertEquals(0xff00f00f.toInt(), pixels[x, 4].toArgb(), "x=$x")
        assertEquals(0xff00ff00.toInt(), pixels[28, 4].toArgb())
        assertEquals(0xff0df805.toInt(), pixels[36, 4].toArgb())
    }

    @Test
    fun translucentLuminanceMatchesLayeredCoverageAcrossStripBoundaries() = svgRasterTest {
        // CSS Masking §7.10.1: multiply unassociated sRGB luminance by alpha, once.
        // Both colors have byte-exact premultiplied channels at their respective opacities.
        val document = assertNotNull(parseSvgDocument("""
            <svg width="16" height="130">
              <mask id="light" maskUnits="userSpaceOnUse" x="0" y="0" width="16" height="130" opacity=".75">
                <rect width="16" height="64" fill="#339966" fill-opacity=".666667"/>
                <rect y="64" width="16" height="65" fill="#cc3366" fill-opacity=".333333"/>
              </mask>
              <rect width="8" height="130" fill="blue" mask="url(#light)"/>
              <rect x="8" width="8" height="130" fill="blue" mask-image="url(#light), none"/>
            </svg>
        """.trimIndent()))
        val pixels = assertNotNull(document.render(SvgRenderOptions { maxRasterScale = 1f })).bitmap.toPixelMap()
        for (row in intArrayOf(0, 63, 64, 127, 128, 129)) {
            // .75 × (2/3 × 127.63, 1/3 × 87.21), rounded to the nearest alpha byte.
            val expected = when {
                row < 64 -> 0x400000ff
                row < 129 -> 0x160000ff
                else -> 0
            }
            assertEquals(expected, pixels[4, row].toArgb(), "single layer at y=$row")
            assertEquals(expected, pixels[12, row].toArgb(), "layered mask at y=$row")
        }
    }
}
