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
    fun subByteAlphaAccumulatesAcrossLayersBeforeTheOnlyDestinationIn() = svgRasterTest {
        val faint = List(8) { "url(#faint)" }.joinToString(",")
        val document = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="12" height="130">
                <mask id="faint">
                    <rect width="12" height="64" fill="#010000"/>
                    <rect y="64" width="12" height="65" fill="#020000"/>
                </mask>
                <rect width="12" height="130" fill="blue" mask-image="$faint"/>
            </svg>
        """.trimIndent()).getOrThrow()
        val pixels = document.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.toPixelMap()
        // 255 × (1 − (1 − a / 255)^8), with a = .2126 or .4252. Rounding each layer loses the signal.
        assertEquals(0x020000ff, pixels[6, 63].toArgb())
        assertEquals(0x030000ff, pixels[6, 64].toArgb())
        assertEquals(0x030000ff, pixels[6, 128].toArgb())
        assertEquals(0, pixels[6, 129].toArgb())
    }

    @Test
    fun maskStacksKeepFractionalColorThroughAllOperatorsAndMixedModes() = svgRasterTest {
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
        val pixels = document.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.toPixelMap()
        for (i in expected.indices) {
            for (y in intArrayOf(0, 63, 64, 129, 130)) {
                assertEquals(0xff000000.toInt() or expected[i], pixels[4 + 8 * i, y].toArgb(), "column $i at $y")
            }
        }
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
