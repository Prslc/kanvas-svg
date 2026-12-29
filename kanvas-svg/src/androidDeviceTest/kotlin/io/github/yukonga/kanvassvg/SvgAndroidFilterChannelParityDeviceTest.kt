package io.github.yukonga.kanvassvg

import android.os.Build
import androidx.compose.ui.graphics.asAndroidBitmap
import org.junit.Assert.assertEquals
import org.junit.Test

class SvgAndroidFilterChannelParityDeviceTest {
    @Test
    fun morphologyUsesThePrimitiveColorSpaceForPremultipliedSamples() {
        val source = """
            <rect width="32" height="64" fill="red" fill-opacity=".5"/>
            <rect x="32" width="32" height="64" fill="blue"/>
        """
        // Max red comes from translucent red, max alpha from opaque blue.
        compare(
            """<feMorphology operator="dilate" radius="1"/>""", source,
            31 to 0xffbc00ff.toInt(), 32 to 0xffbc00ff.toInt(), 30 to 0x80ff0000.toInt(),
        )
        compare(
            """<feMorphology operator="dilate" radius="1" color-interpolation-filters="sRGB"/>""", source,
            31 to 0xff8000ff.toInt(), 32 to 0xff8000ff.toInt(), 30 to 0x80ff0000.toInt(),
        )
        compare(
            """<feMorphology operator="erode" radius="1"/>""",
            """
                <rect width="32" height="64" fill="red" fill-opacity=".5"/>
                <rect x="32" width="32" height="64" fill="#8000ff"/>
            """,
            31 to 0x80af0000.toInt(), 32 to 0x80af0000.toInt(),
        )
    }

    @Test
    fun eitherNonpositiveRadiusMakesMorphologyAnIdentityBeforeTheNextPrimitive() {
        for (radius in listOf("1 0", "0 1", "1 -1", "-1 1")) {
            compare(
                """
                    <feMorphology operator="erode" radius="$radius" result="kept"/>
                    <feOffset in="kept" dx="4"/>
                """,
                """<rect x="28" y="32" width="1" height="1" fill="red"/>""",
                32 to 0xffff0000.toInt(), 28 to 0, 31 to 0,
            )
        }
    }

    @Test
    fun continuousTransferIsEvaluatedBeforeClampingWithOrWithoutDiscreteSiblings() {
        for (green in listOf("", """<feFuncG type="discrete" tableValues="0 1"/>""")) {
            compare(
                """
                    <feComponentTransfer color-interpolation-filters="sRGB">
                        <feFuncR type="linear" slope="1020" intercept="-512"/>
                        $green
                    </feComponentTransfer>
                """,
                """
                    <rect width="32" height="64" fill="#800000"/>
                    <rect x="32" width="32" height="64" fill="#814000"/>
                """,
                16 to 0xff000000.toInt(), 48 to (if (green.isEmpty()) 0xffff4000.toInt() else 0xffff0000.toInt()),
            )
        }
    }

    @Test
    fun discreteTransferDoesNotInterpolateAcrossAlphaOrColorSteps() {
        // 28/255 < 1/9 < 29/255. Mix a nine-bin alpha step with two red bins and continuous G/B.
        compare(
            """
                <feComponentTransfer>
                    <feFuncA type="discrete" tableValues="0 1 1 1 1 1 1 1 1"/>
                    <feFuncR type="discrete" tableValues="1 0"/>
                    <feFuncG type="linear" slope=".25"/>
                    <feFuncB type="table" tableValues="1 0"/>
                </feComponentTransfer>
            """,
            """
                <rect width="32" height="64" fill="yellow" fill-opacity=".11"/>
                <rect x="32" width="32" height="64" fill="yellow" fill-opacity=".114"/>
            """,
            16 to 0, 48 to 0xff0089ff.toInt(),
        )
        compare(
            """
                <feComponentTransfer color-interpolation-filters="sRGB">
                    <feFuncR type="discrete" tableValues="0 1 1 1 1 1 1 1 1"/>
                    <feFuncG type="linear" slope=".25"/>
                    <feFuncB type="discrete" tableValues="1 0 1"/>
                </feComponentTransfer>
            """,
            """
                <rect width="32" height="64" fill="#1cff54"/>
                <rect x="32" width="32" height="64" fill="#1dff55"/>
            """,
            16 to 0xff0040ff.toInt(), 48 to 0xffff4000.toInt(),
        )
    }

    @Test
    fun mergingAShiftedAlphaBlurStillConvertsTheColoredForeground() {
        compare(
            """
                <feGaussianBlur in="SourceAlpha" stdDeviation="1 0"/>
                <feOffset dx="20" result="shade"/>
                <feMerge><feMergeNode in="shade"/><feMergeNode in="SourceGraphic"/></feMerge>
            """,
            """
                <rect width="16" height="64" fill="blue"/>
                <rect x="20" width="16" height="64" fill="red" fill-opacity=".5"/>
            """,
            8 to 0xff0000ff.toInt(), 28 to 0xffbc0000.toInt(), 63 to 0,
        )
    }

    @Test
    fun oppositeOffsetsDoNotRestorePixelsOutsideTheIntermediateRegion() {
        compare(
            """<feOffset dx="16"/><feOffset dx="-16"/>""",
            """<rect width="64" height="64" fill="lime"/>""",
            47 to 0xff00ff00.toInt(), 48 to 0, 60 to 0,
        )
    }

    private fun compare(primitives: String, source: String, vararg samples: Pair<Int, Int>) {
        // A 64×64 filter surface exercises the offscreen RenderEffect path on supported devices.
        val document = checkNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="64" height="64">
                <filter id="f" filterUnits="userSpaceOnUse" x="0" y="0" width="64" height="64">
                    $primitives
                </filter>
                <g filter="url(#f)">$source</g>
            </svg>
        """.trimIndent().encodeToByteArray()))
        val before = androidTier1FilterExecutions + androidTier2FilterExecutions
        for (software in listOf(true, false)) {
            val options = SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = software }
            val result = checkNotNull(document.render(options)).bitmap.asAndroidBitmap()
            try {
                for ((x, expected) in samples) {
                    assertEquals("$primitives at x=$x, software=$software", expected, result.getPixel(x, 32))
                }
            } finally {
                result.recycle()
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            assertEquals("Expected GPU execution for $primitives", 1, androidTier1FilterExecutions + androidTier2FilterExecutions - before)
        }
    }
}
