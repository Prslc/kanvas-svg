package io.github.yukonga.kanvassvg

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import io.github.yukonga.kanvassvg.graphics.Bitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SvgFilterChannelParityTest {
    @Test
    fun morphologyComparesPremultipliedColorsInThePrimitiveColorSpace() = svgRasterTest {
        // The maximum red is 128/255, but the maximum alpha comes from opaque blue.
        // Encoding that linear red at alpha 1 gives 188, not 128 (Filter Effects 1 §9.17).
        for ((space, expected) in listOf("" to 0xffbc00ff.toInt(), "sRGB" to 0xff8000ff.toInt())) {
            compare(
                primitives = """<feMorphology operator="dilate" radius="1"/>""",
                source = """
                    <rect width="32" height="64" fill="red" fill-opacity=".5"/>
                    <rect x="32" width="32" height="64" fill="blue"/>
                """,
                space = space,
            ) { pixels ->
                assertEquals(expected, pixels[31, 32].toArgb(), space)
                assertEquals(expected, pixels[32, 32].toArgb(), space)
                assertEquals(0x80ff0000.toInt(), pixels[30, 32].toArgb(), space)
            }
        }
    }

    @Test
    fun erosionCanTakeItsMinimumAlphaAndMinimumRedFromDifferentPixels() = svgRasterTest {
        // The minimum linear red is linearize(128/255). Unpremultiplying by 128/255
        // and encoding back to sRGB gives 175. In sRGB both premultiplied reds equal 128.
        for ((space, expected) in listOf("" to 0x80af0000.toInt(), "sRGB" to 0x80ff0000.toInt())) {
            compare(
                primitives = """<feMorphology operator="erode" radius="1"/>""",
                source = """
                    <rect width="32" height="64" fill="red" fill-opacity=".5"/>
                    <rect x="32" width="32" height="64" fill="#8000ff"/>
                """,
                space = space,
            ) { pixels ->
                assertEquals(expected, pixels[31, 32].toArgb(), space)
                assertEquals(expected, pixels[32, 32].toArgb(), space)
            }
        }
    }

    @Test
    fun morphologyMatchesEveryWindowIncludingShortFinalBlocksAndTransparentBorders() = svgRasterTest {
        val width = 13
        val height = 8
        fun rgb(x: Int, y: Int) = ((x * 37 + y * 13) % 256 shl 16) or
            ((x * 11 + y * 79) % 256 shl 8) or ((x * 53 + y * 7) % 256)
        val source = buildString {
            for (y in 0 until height) for (x in 0 until width) {
                val color = rgb(x, y).toString(16).padStart(6, '0')
                append("<rect x='$x' y='$y' width='1' height='1' fill='#$color'/>")
            }
        }
        for (dilate in listOf(true, false)) for ((rx, ry) in listOf(2 to 1, 1 to 3, 13 to 2)) {
            val op = if (dilate) "dilate" else "erode"
            val doc = parseSvgDocumentResult("""
                <svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height">
                    <filter id="f" x="0" y="0" width="100%" height="100%" color-interpolation-filters="sRGB">
                        <feMorphology operator="$op" radius="$rx $ry"/>
                    </filter>
                    <g filter="url(#f)">$source</g>
                </svg>
            """.trimIndent()).getOrThrow()
            val pixels = doc.renderResult(SvgRenderOptions { softwareFiltering = true; maxRasterScale = 1f })
                .getOrThrow().bitmap.toPixelMap()
            // Independent 2D reference, not two separable passes. Outside samples are transparent black.
            for (y in 0 until height) for (x in 0 until width) {
                var expected = 0
                for (shift in 0..24 step 8) {
                    var channel = if (dilate) 0 else 255
                    for (j in y - ry..y + ry) for (i in x - rx..x + rx) {
                        val pixel = if (i in 0 until width && j in 0 until height) rgb(i, j) or (255 shl 24) else 0
                        val sample = pixel ushr shift and 255
                        channel = if (dilate) maxOf(channel, sample) else minOf(channel, sample)
                    }
                    expected = expected or (channel shl shift)
                }
                assertEquals(expected, pixels[x, y].toArgb(), "$op $rx $ry at $x,$y")
            }
        }
    }

    @Test
    fun dilationUsesTheRequestedRadiusOnEachAxisAcrossRenders() = svgRasterTest {
        for ((rx, ry) in listOf(3 to 2, 1 to 4, 2 to 3)) {
            compare(
                primitives = """<feMorphology operator="dilate" radius="$rx $ry"/>""",
                source = """<rect x="32" y="32" width="1" height="1" fill="#00ff00"/>""",
            ) { pixels ->
                assertEquals(0xff00ff00.toInt(), pixels[32 - rx, 32 + ry].toArgb())
                assertEquals(0xff00ff00.toInt(), pixels[32 + rx, 32 - ry].toArgb())
                assertEquals(0, pixels[33 + rx, 32].toArgb())
                assertEquals(0, pixels[32, 31 - ry].toArgb())
            }
        }
    }

    @Test
    fun anAlphaOnlyBranchStillMergesColoredLayersInLinearLight() = svgRasterTest {
        compare(
            primitives = """
                <feGaussianBlur in="SourceAlpha" stdDeviation="1 0"/>
                <feOffset dx="20" result="shade"/>
                <feMerge><feMergeNode in="shade"/><feMergeNode in="SourceGraphic"/></feMerge>
            """,
            source = """
                <rect width="16" height="64" fill="blue"/>
                <rect x="20" width="16" height="64" fill="red" fill-opacity=".5"/>
            """,
        ) { pixels ->
            assertEquals(0xff0000ff.toInt(), pixels[8, 32].toArgb())
            assertEquals(0xffbc0000.toInt(), pixels[28, 32].toArgb())
            assertEquals(0, pixels[63, 32].toArgb())
        }
    }

    @Test
    fun aNonpositiveMorphologyRadiusPreservesBothAxesAndTheNamedResult() = svgRasterTest {
        for (radius in listOf("1 0", "0 1", "1 -1", "-1 1")) {
            compare(
                primitives = """
                    <feMorphology operator="erode" radius="$radius" result="kept"/>
                    <feOffset in="kept" dx="4"/>
                """,
                source = """<rect x="28" y="32" width="1" height="1" fill="red"/>""",
            ) { pixels ->
                assertEquals(0xffff0000.toInt(), pixels[32, 32].toArgb(), radius)
                assertEquals(0, pixels[28, 32].toArgb(), radius)
                assertEquals(0, pixels[31, 32].toArgb(), radius)
                assertEquals(0, pixels[32, 31].toArgb(), radius)
            }
        }
    }

    @Test
    fun aSingleZeroBlurDeviationOnlyDisablesItsOwnAxis() = svgRasterTest {
        for (sigma in listOf("2 0", "0 2")) {
            compare(
                primitives = """<feGaussianBlur stdDeviation="$sigma"/>""",
                source = """<rect x="24" y="24" width="16" height="16" fill="red"/>""",
                space = "sRGB",
            ) { pixels ->
                val xAlpha = pixels[23, 32].alpha
                val yAlpha = pixels[32, 23].alpha
                assertEquals(0f, if (sigma == "2 0") yAlpha else xAlpha, sigma)
                val blurred = if (sigma == "2 0") xAlpha else yAlpha
                assertTrue(blurred > 0f && blurred < 0.5f, sigma)
            }
        }
    }

    @Test
    fun continuousTransferIsEvaluatedBeforeClampingWithOrWithoutDiscreteSiblings() = svgRasterTest {
        // At 128/255 the linear output is exactly 0, and at 129/255 it is 4 (clamped to 1).
        for (green in listOf("", """<feFuncG type="discrete" tableValues="0 1"/>""")) {
            compare(
                primitives = """
                    <feComponentTransfer>
                        <feFuncR type="linear" slope="1020" intercept="-512"/>
                        $green
                    </feComponentTransfer>
                """,
                source = """
                    <rect width="32" height="64" fill="#800000"/>
                    <rect x="32" width="32" height="64" fill="#814000"/>
                """,
                space = "sRGB",
                direct = true,
            ) { pixels ->
                assertEquals(0xff000000.toInt(), pixels[16, 32].toArgb(), green)
                assertEquals(if (green.isEmpty()) 0xffff4000.toInt() else 0xffff0000.toInt(), pixels[48, 32].toArgb(), green)
            }
        }
    }

    @Test
    fun discreteAlphaRetainsStepsAlongsideContinuousAndDiscreteColors() = svgRasterTest {
        // 28/255 < 1/9 < 29/255. The red input at 1 selects the last of two bins;
        // the continuous green output is 0.25 in linearRGB (137 in sRGB).
        compare(
            primitives = """
                <feComponentTransfer>
                    <feFuncA type="discrete" tableValues="0 1 1 1 1 1 1 1 1"/>
                    <feFuncR type="discrete" tableValues="1 0"/>
                    <feFuncG type="linear" slope=".25"/>
                    <feFuncB type="table" tableValues="1 0"/>
                </feComponentTransfer>
            """,
            source = """
                <rect width="32" height="64" fill="yellow" fill-opacity=".11"/>
                <rect x="32" width="32" height="64" fill="yellow" fill-opacity=".114"/>
            """,
        ) { pixels ->
            assertEquals(0, pixels[16, 32].toArgb())
            assertEquals(0xff0089ff.toInt(), pixels[48, 32].toArgb())
        }
    }

    @Test
    fun discreteSrgbChannelsUseIndependentBinsIncludingAnExactBoundary() = svgRasterTest {
        // Red straddles 1/9; blue goes from 84/255 to exactly 1/3, the start of the second bin.
        compare(
            primitives = """
                <feComponentTransfer>
                    <feFuncR type="discrete" tableValues="0 1 1 1 1 1 1 1 1"/>
                    <feFuncG type="linear" slope=".25"/>
                    <feFuncB type="discrete" tableValues="1 0 1"/>
                </feComponentTransfer>
            """,
            source = """
                <rect width="32" height="64" fill="#1cff54"/>
                <rect x="32" width="32" height="64" fill="#1dff55"/>
            """,
            space = "sRGB",
        ) { pixels ->
            assertEquals(0xff0040ff.toInt(), pixels[16, 32].toArgb())
            assertEquals(0xffff4000.toInt(), pixels[48, 32].toArgb())
        }
    }

    @Test
    fun defaultResolutionBlurAndTransferKeepBothAxesAndStraightRed() = svgRasterTest {
        // At the default 2x resolution each full plane contains 2048² samples. The two
        // blur passes and the transfer must also leave room for padded convolution lines.
        val document = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="1024" height="1024">
                <filter id="f" filterUnits="userSpaceOnUse" x="0" y="0" width="1024" height="1024" color-interpolation-filters="sRGB">
                    <feGaussianBlur stdDeviation="1"/>
                    <feComponentTransfer><feFuncR type="linear" slope=".5"/></feComponentTransfer>
                </filter>
                <rect x="512" y="512" width="512" height="512" fill="red" filter="url(#f)"/>
            </svg>
        """.trimIndent().encodeToByteArray()))
        val pixels = document.renderResult().getOrThrow().bitmap.toPixelMap()
        assertEquals(0xff800000.toInt(), pixels[1536, 1536].toArgb())
        assertTrue(pixels[1023, 1536].alpha > 0f)
        assertTrue(pixels[1536, 1023].alpha > 0f)
        assertEquals(0, pixels[512, 512].toArgb())
    }

    @Test
    fun fractionalFilterEnvelopeFitsThePixelBudgetWithoutChangingUserCoordinates() = svgRasterTest {
        // The device envelope is 2049 × 2048; fitting the actual region needs only 2048².
        val document = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="2048" height="2048">
                <filter id="f" filterUnits="userSpaceOnUse" x=".25" y="0" width="2048" height="2048">
                    <feFlood x="1024" flood-color="lime"/>
                </filter>
                <rect width="2048" height="2048" filter="url(#f)"/>
            </svg>
        """.trimIndent().encodeToByteArray()))
        val pixels = document.renderResult(SvgRenderOptions {
            maxRasterScale = 1f
            maxRasterSide = 4096
        }).getOrThrow().bitmap.toPixelMap()
        assertEquals(0, pixels[512, 1024].toArgb())
        assertEquals(0xff00ff00.toInt(), pixels[1536, 1024].toArgb())
    }

    @Test
    fun continuousTransferDoesNotRoundANonSourceInputToAByte() = svgRasterTest {
        // 1020 × .5 − 511 = -1; rounding .5 to 128/255 first would give 1 instead.
        compare(
            primitives = """
                <feColorMatrix values=".5 0 0 0 .5  0 0 0 0 0  0 0 0 0 0  0 0 0 1 0"/>
                <feComponentTransfer><feFuncR type="linear" slope="1020" intercept="-511"/></feComponentTransfer>
            """,
            source = """
                <rect width="32" height="64" fill="black"/>
                <rect x="32" width="32" height="64" fill="white"/>
            """,
            space = "sRGB",
            requireSkia = false,
            direct = true,
        ) { pixels ->
            assertEquals(0xff000000.toInt(), pixels[16, 32].toArgb())
            assertEquals(0xffff0000.toInt(), pixels[48, 32].toArgb())
        }
    }

    @Test
    fun intermediateAlphaMustNotRoundAcrossADiscreteThreshold() = svgRasterTest {
        // 0.1115 is above 1/9 but rounds to 28/255 in an 8-bit intermediate.
        compare(
            primitives = """
                <feColorMatrix values="1 0 0 0 0  0 1 0 0 0  0 0 1 0 0  0 0 0 0 .1115"/>
                <feComponentTransfer><feFuncA type="discrete" tableValues="0 1 1 1 1 1 1 1 1"/></feComponentTransfer>
            """,
            source = """<rect width="64" height="64" fill="lime"/>""",
            requireSkia = false,
        ) { pixels ->
            assertEquals(0xff00ff00.toInt(), pixels[32, 32].toArgb())
        }
    }

    @Test
    fun offsetInheritsTheDeclaredWidthNotTheClippedFloodStorage() = svgRasterTest {
        compare(
            primitives = """<feFlood x="-32" width="64" flood-color="lime"/><feOffset x="0" dx="32"/>""",
            source = """<rect width="64" height="64" fill="red"/>""",
            direct = true,
        ) { pixels ->
            assertEquals(0, pixels[16, 32].toArgb())
            assertEquals(0xff00ff00.toInt(), pixels[48, 32].toArgb())
        }
    }

    @Test
    fun aStandardInputMakesTheFilterRegionTheDefaultEvenInAMerge() = svgRasterTest {
        compare(
            primitives = """
                <feFlood y="-32" height="64" flood-color="lime" result="cell"/>
                <feMerge y="-32"><feMergeNode in="SourceGraphic"/><feMergeNode in="cell"/></feMerge>
            """,
            source = """<rect width="64" height="64" fill="red"/>""",
            direct = true,
        ) { pixels ->
            assertEquals(0xff00ff00.toInt(), pixels[32, 16].toArgb())
            assertEquals(0, pixels[32, 48].toArgb())
        }
    }

    @Test
    fun faintFloodDisplacementUsesStraightChannelsOnlyInsideItsSubregion() = svgRasterTest {
        for (space in listOf("sRGB", "")) {
            // Even a 16-bit premultiplied map would round red to zero at this opacity.
            compare(
                primitives = """
                    <feFlood width="44" flood-color="#800000" flood-opacity=".00001" result="map"/>
                    <feDisplacementMap in="SourceGraphic" in2="map" scale="32" xChannelSelector="R" yChannelSelector="R"/>
                """,
                source = """<rect x="28" width="8" height="64" fill="lime"/>""",
                space = space,
                direct = true,
            ) { pixels ->
                // Red is 128/255 in sRGB, ~.216 in the default linearRGB. Outside the map
                // transparent black moves the stripe 16px right, regardless of color space.
                val lime = 0xff00ff00.toInt()
                assertEquals(if (space == "sRGB") lime else 0, pixels[32, 32].toArgb())
                assertEquals(if (space == "sRGB") 0 else lime, pixels[41, 32].toArgb())
                assertEquals(lime, pixels[48, 32].toArgb())
            }
        }
    }

    @Test
    fun shiftedPixelsCannotReturnAfterLeavingTheFilterRegion() = svgRasterTest {
        compare(
            primitives = """<feOffset dx="16"/><feOffset dx="-16"/>""",
            source = """<rect width="64" height="64" fill="lime"/>""",
            direct = true,
        ) { pixels ->
            assertEquals(0xff00ff00.toInt(), pixels[47, 32].toArgb())
            assertEquals(0, pixels[48, 32].toArgb())
            assertEquals(0, pixels[60, 32].toArgb())
        }
    }

    @Test
    fun fractionalBoundsRetainTheLastColumnButClipTheFirstSampleBeforeOffsets() = svgRasterTest {
        for (origin in listOf("0", ".75")) {
            compare(
                primitives = """<feOffset dx="32"/><feOffset dx="-32"/>""",
                source = """
                    <rect x="16" width="1" height="64" fill="lime"/>
                    <rect x="32" width="1" height="64" fill="red"/>
                    <rect x="33" width="1" height="64" fill="blue"/>
                """,
                origin = origin,
                direct = true,
            ) { pixels ->
                assertEquals(0xff00ff00.toInt(), pixels[16, 32].toArgb(), origin)
                assertEquals(0, pixels[31, 32].toArgb(), origin)
                assertEquals(if (origin == "0") 0 else 0xffff0000.toInt(), pixels[32, 32].toArgb(), origin)
                assertEquals(0, pixels[33, 32].toArgb(), origin)
            }
        }
    }

    @Test
    fun convolutionWrapExcludesTheGridPaddingOnDirectAndRasterDraws() = svgRasterTest {
        compare(
            primitives = """<feConvolveMatrix order="5 1" targetX="0" kernelMatrix="1 0 0 0 0" edgeMode="wrap"/>""",
            source = """<rect x="3" width="1" height="64" fill="red"/>""",
            origin = ".75",
            filterWidth = "6",
            direct = true,
        ) { pixels ->
            // The reversed kernel samples 9.5. Wrap the six covered columns, not all seven allocated ones.
            assertEquals(0xffff0000.toInt(), pixels[5, 32].toArgb())
            assertEquals(0, pixels[4, 32].toArgb())
            assertEquals(0, pixels[6, 32].toArgb())
        }
    }

    @Test
    fun tileRepeatsTheDeclaredPeriodThroughNamedAndImplicitSubregions() = svgRasterTest {
        for ((width, repeat) in listOf("4" to 8, "4.5" to 9)) {
            compare(
                primitives = """
                    <feOffset x="1.75" width="$width" result="cell"/>
                    <feOffset in="cell"/>
                    <feTile/>
                """,
                source = """<rect x="3.75" width="2" height="64" fill="red"/>""",
                origin = ".75",
                filterWidth = "16",
                direct = true,
                requireSkia = false,
            ) { pixels ->
                assertEquals(0xffff0000.toInt(), pixels[4, 32].toArgb(), width)
                assertEquals(0xffff0000.toInt(), pixels[4 + repeat, 32].toArgb(), width)
                assertEquals(0, pixels[2 + repeat, 32].toArgb(), width)
            }
        }
    }

    @Test
    fun omittedTileOriginUsesTheFilterEdgeRatherThanTheFirstAllocatedColumn() = svgRasterTest {
        // The default cell starts at .25 and ends at 4.75. It therefore includes x=4.5,
        // which would lie outside the cell if the origin were snapped to zero.
        compare(
            primitives = """<feOffset width="4.5"/><feTile/>""",
            source = """<rect x="4" width="1" height="64" fill="red"/>""",
            origin = ".25",
            filterWidth = "16.5",
            direct = true,
            requireSkia = false,
        ) { pixels ->
            assertEquals(0xffff0000.toInt(), pixels[4, 32].toArgb())
            assertEquals(0xffff0000.toInt(), pixels[13, 32].toArgb())
            assertEquals(0, pixels[12, 32].toArgb())
        }
    }

    @Test
    fun clippedTileKeepsTheMissingPortionTransparentInEveryCopy() = svgRasterTest {
        compare(
            primitives = """<feFlood x="-1" width="5" flood-color="lime"/><feTile/>""",
            source = """<rect width="64" height="64" fill="red"/>""",
            direct = true,
            requireSkia = false,
        ) { pixels ->
            for (x in 0 until 20) {
                assertEquals(if (x % 5 == 4) 0 else 0xff00ff00.toInt(), pixels[x, 32].toArgb(), "x=$x")
            }
        }
    }

    @Test
    fun halfPixelTileUsesTheOnlyCoveredCenterOnEachAxis() = svgRasterTest {
        compare(
            primitives = """<feFlood flood-color="red"/><feTile/>""",
            source = """<rect width="64" height="64" fill="lime"/>""",
            origin = ".5",
            originY = ".5",
            filterWidth = "1",
            filterHeight = "1",
            direct = true,
            requireSkia = false,
        ) { pixels ->
            assertEquals(0xffff0000.toInt(), pixels[0, 0].toArgb())
            assertEquals(0, pixels[1, 0].toArgb())
            assertEquals(0, pixels[0, 1].toArgb())
        }
    }

    @Test
    fun fractionalTileSeamsRemainOpaqueOnBothAxes() = svgRasterTest {
        compare(
            primitives = """<feFlood x="1.25" y="1.75" width="4.5" height="3.5" flood-color="lime"/><feTile/>""",
            source = """<rect width="64" height="64" fill="red"/>""",
            direct = true,
            requireSkia = false,
        ) { pixels ->
            for (y in 0 until 14) for (x in 0 until 18) {
                assertEquals(0xff00ff00.toInt(), pixels[x, y].toArgb(), "($x,$y)")
            }
        }
    }

    @Test
    fun primitiveCoordinatesUseTheDeviceGridNotTheFractionalFilterEdge() = svgRasterTest {
        compare(
            primitives = """<feFlood x="8" width="1" flood-color="lime"/>""",
            source = """<rect width="64" height="64" fill="red"/>""",
            origin = ".75",
            direct = true,
        ) { pixels ->
            assertEquals(0, pixels[7, 32].toArgb())
            assertEquals(0xff00ff00.toInt(), pixels[8, 32].toArgb())
            assertEquals(0, pixels[9, 32].toArgb())
        }
    }

    @Test
    fun filterWithNoCoveredSampleCentersCannotGenerateAFlood() = svgRasterTest {
        compare(
            primitives = """<feFlood flood-color="lime"/>""",
            source = """<rect width="64" height="64" fill="red"/>""",
            origin = ".125",
            filterWidth = ".25",
            direct = true,
            requireSkia = false,
        ) { pixels ->
            assertEquals(0, pixels[0, 32].toArgb())
            assertEquals(0, pixels[1, 32].toArgb())
        }
    }

    @Test
    fun fractionalFilterClipsImageAndSourceInputsBeforeMovingThem() = svgRasterTest {
        for (input in listOf("SourceGraphic", "SourceAlpha", "image")) {
            val image = if (input == "image") """<feImage href="#stripes" result="image"/>""" else ""
            compare(
                primitives = """$image<feOffset in="$input" dx="8"/>""",
                source = """
                    <g id="stripes">
                        <rect width="1" height="64" fill="red"/>
                        <rect x="8" width="1" height="64" fill="lime"/>
                    </g>
                """,
                origin = ".75",
                direct = true,
                requireSkia = input != "image",
            ) { pixels ->
                assertEquals(0, pixels[8, 32].toArgb(), input)
                assertEquals(if (input == "SourceAlpha") 0xff000000.toInt() else 0xff00ff00.toInt(), pixels[16, 32].toArgb(), input)
            }
        }
    }

    private fun compare(
        primitives: String,
        source: String,
        space: String = "",
        direct: Boolean = false,
        requireSkia: Boolean = true,
        origin: String = "0",
        originY: String = "0",
        filterWidth: String = "64",
        filterHeight: String = "64",
        check: (PixelMap) -> Unit,
    ) {
        val interpolation = if (space.isEmpty()) "" else "color-interpolation-filters=\"$space\""
        val document = assertNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="64" height="64">
                <filter id="f" filterUnits="userSpaceOnUse" x="$origin" y="$originY" width="$filterWidth" height="$filterHeight" $interpolation>
                    $primitives
                </filter>
                <g filter="url(#f)">$source</g>
            </svg>
        """.trimIndent().encodeToByteArray()))
        val software = SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = true }
        val normal = SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = false }
        check(assertNotNull(document.render(software)).bitmap.toPixelMap())
        val before = platformSvgFilterExecutions
        check(assertNotNull(document.render(normal)).bitmap.toPixelMap())
        if (requireSkia) assertEquals(1, platformSvgFilterExecutions - before, "Expected Skia execution for $primitives")
        if (direct) {
            val target = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            try {
                assertIs<SvgResult.Success<List<SvgLinkRegion>>>(
                    document.drawResult(target.newCanvas().asComposeCanvas(), Size(64f, 64f), normal),
                )
                check(target.asImageBitmap().toPixelMap())
            } finally {
                target.recycle()
            }
        }
    }
}
