package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SvgLuminanceMaskTest {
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
