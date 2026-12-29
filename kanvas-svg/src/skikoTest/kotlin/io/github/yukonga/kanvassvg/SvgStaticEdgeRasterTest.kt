package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SvgStaticEdgeRasterTest {
    @Test
    fun rotatedMarkerWithAnOffsetViewBoxKeepsTheSameEdgeCoverageAsItsOutline() = svgRasterTest {
        val triangle = """<path d="M0 -5L5 5H-5Z" fill="lime"/>"""
        assertPixelsMatch(
            actual = """
                <marker id="tip" markerUnits="userSpaceOnUse" viewBox="-5 -5 10 10"
                        markerWidth="20" markerHeight="20" orient="45">$triangle</marker>
                <path d="M24 20H32" fill="none" marker-start="url(#tip)"/>
            """,
            expected = """<g transform="translate(24 20) rotate(45) scale(2)">$triangle</g>""",
        )
    }

    @Test
    fun markerOverflowMatchesAnExplicitClipInTheViewBoxCoordinates() = svgRasterTest {
        val triangle = "M18 28L26 28L22 36Z"
        assertPixelsMatch(
            actual = """
                <marker id="tip" markerUnits="userSpaceOnUse" viewBox="20 30 4 4" refX="22" refY="32"
                        markerWidth="12" markerHeight="8" orient="45" overflow="hidden">
                    <path d="$triangle" fill="lime"/>
                </marker>
                <path d="M24 20H32" fill="none" marker-start="url(#tip)"/>
            """,
            expected = """
                <clipPath id="viewport"><rect x="19" y="30" width="6" height="4"/></clipPath>
                <g transform="translate(24 20) rotate(45) matrix(2 0 0 2 -44 -64)">
                    <path d="$triangle" fill="lime" clip-path="url(#viewport)"/>
                </g>
            """,
        )
    }

    @Test
    fun clippingDoesNotChangeSiblingPaintOrder() = svgRasterTest {
        val first = """<rect width="15" height="15" fill="purple"/>"""
        val clipped = """<rect width="30" height="30" fill="purple" clip-path="url(#clip)"/>"""
        val clip = """<clipPath id="clip"><rect width="10" height="10"/></clipPath>"""
        val transform = "translate(2.8 4.8) scale(.96)"
        assertPixelsMatch(
            actual = """$clip<g transform="$transform">$first$clipped</g>""",
            expected = """$clip<g transform="$transform">$first<g>$clipped</g></g>""",
        )
        val pixels = render("""
            <rect width="10" height="10" fill="red" opacity=".5"/><rect width="8" height="8" fill="red"/>
            <rect x="12" width="10" height="10" rx="5" fill="blue"/><rect x="12" width="4" height="4" fill="blue"/>
            <rect x="25" width="10" height="10" fill="red"/><rect x="25" width="8" height="8" fill="lime"/>
            <rect y="12" width="6" height="6" fill="red"/><rect y="12" width="8" height="8" fill="red"/>
            <rect y="22" width="8" height="8" fill="red"/><rect y="22" width="8" height="8" fill="red" transform="translate(10)"/>
        """)
        for ((x, y) in listOf(3 to 3, 7 to 19, 12 to 24)) assertEquals(0xffff0000.toInt(), pixels[x, y].toArgb())
        assertEquals(0xff0000ff.toInt(), pixels[12, 0].toArgb())
        assertEquals(0xff00ff00.toInt(), pixels[26, 2].toArgb())
    }

    @Test
    fun opaqueMaskPreservesCoverageOfTransformedSubpixelEdges() = svgRasterTest {
        fun shape(mask: String) = """
            <rect x="4.25" y="3.25" width="10.5" height="4.5" fill="red"
                  transform="rotate(8 10 6)" $mask/>
        """
        assertPixelsMatch(
            actual = """
                <mask id="opaque" maskUnits="userSpaceOnUse" x="1.2" y="1.4" width="16.6" height="8.2">
                    <rect width="24" height="12" fill="white"/>
                </mask>
                ${shape("mask='url(#opaque)'")}
            """,
            expected = shape(""),
        )
    }

    @Test
    fun linearRgbGradientInterpolatesInLinearLight() = svgRasterTest {
        val stops = """<stop stop-color="white"/><stop offset="1" stop-color="blue"/>"""
        val pixels = render("""
            <linearGradient id="linear" color-interpolation="linearRGB">$stops</linearGradient>
            <linearGradient id="srgb">$stops</linearGradient>
            <rect x="2.5" y="2" width="16" height="6" fill="url(#linear)"/>
            <rect x="2.5" y="12" width="16" height="6" fill="url(#srgb)"/>
        """)
        assertEquals(0xffbcbcff.toInt(), pixels[10, 5].toArgb())
        assertEquals(0xff8080ff.toInt(), pixels[10, 15].toArgb())
    }

    private fun assertPixelsMatch(actual: String, expected: String) {
        val rendered = render(actual)
        val reference = render(expected)
        for (y in 0 until rendered.height) for (x in 0 until rendered.width) {
            assertEquals(reference[x, y], rendered[x, y], "at ($x, $y)")
        }
    }

    private fun render(body: String) = assertNotNull(renderSvgImage(
        "<svg xmlns='http://www.w3.org/2000/svg' width='48' height='40'>$body</svg>".encodeToByteArray(),
        SvgParseOptions { maxBytes = 4096 },
        SvgRenderOptions { maxLayoutSide = 48; maxRasterSide = 48 },
    )).bitmap.toPixelMap()
}
