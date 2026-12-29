package io.github.yukonga.kanvassvg

import android.graphics.Bitmap as AndroidBitmap
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.HardwareBufferRenderer
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SvgAndroidGpuFilterDeviceTest {
    @Test
    fun allAgslShadersCompileAndTwoTierGpuFiltersMatchSoftwareReference() {
        val shaderErrors = verifyAllAgslShadersCompile()
        assertEquals("All AGSL shaders must compile cleanly: $shaderErrors", emptyList<String>(), shaderErrors)

        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="160" height="160">
              <defs>
                <!-- Tier 1: procedural flood + arithmetic in linearRGB -->
                <filter id="procArith" x="0" y="0" width="100%" height="100%">
                  <feFlood flood-color="#4080c0" result="fl"/>
                  <feComposite in="SourceGraphic" in2="fl" operator="arithmetic" k1="0" k2="0.5" k3="0.5" k4="0"/>
                </filter>
                <!-- Tier 2: two non-procedural inputs in arithmetic (linearRGB) -->
                <filter id="twoInputArith" x="0" y="0" width="100%" height="100%">
                  <feOffset in="SourceGraphic" dx="8" dy="8" result="shifted"/>
                  <feComposite in="SourceGraphic" in2="shifted" operator="arithmetic" k1="0.2" k2="0.6" k3="0.4" k4="0"/>
                </filter>
                <!-- Tier 2: non-procedural map feDisplacementMap (offset SourceGraphic as displacement field) -->
                <linearGradient id="dispGrad" x1="0" y1="0" x2="1" y2="0">
                  <stop offset="0" stop-color="#ff4020"/>
                  <stop offset="1" stop-color="#2080ff"/>
                </linearGradient>
                <filter id="nonProcDisp" x="0" y="0" width="100%" height="100%" color-interpolation-filters="sRGB">
                  <feOffset in="SourceGraphic" dx="0" dy="0" result="mapImg"/>
                  <feDisplacementMap in="SourceGraphic" in2="mapImg" scale="16" xChannelSelector="R" yChannelSelector="B"/>
                </filter>
                <!-- Tier 2: per-primitive subregion clipping with feTile -->
                <filter id="subregionTile" filterUnits="userSpaceOnUse" x="0" y="80" width="80" height="80" color-interpolation-filters="sRGB">
                  <feFlood x="0" y="80" width="16" height="16" flood-color="#20a060" result="cell"/>
                  <feTile in="cell" x="8" y="88" width="64" height="64"/>
                </filter>
              </defs>
              <rect x="4" y="4" width="72" height="72" fill="#d04020" filter="url(#procArith)"/>
              <rect x="84" y="4" width="68" height="68" fill="#c06020" filter="url(#twoInputArith)"/>
              <rect x="84" y="84" width="72" height="72" fill="url(#dispGrad)" filter="url(#nonProcDisp)"/>
              <rect x="0" y="80" width="80" height="80" fill="#000000" filter="url(#subregionTile)"/>
            </svg>
        """.trimIndent().encodeToByteArray()

        val document = parseSvgDocument(svg)
        assertNotNull(document)
        val t1Before = androidTier1FilterExecutions
        val t2Before = androidTier2FilterExecutions
        val accelerated = document!!.render(
            SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = false },
        )!!.bitmap.asAndroidBitmap()
        val t1Count = androidTier1FilterExecutions - t1Before
        val t2Count = androidTier2FilterExecutions - t2Before
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            assertEquals("Expected Tier 1 GPU execution for procArith", 1, t1Count)
            assertEquals("Expected Tier 2 GPU execution for twoInputArith, nonProcDisp, subregionTile", 3, t2Count)
        }

        val software = document.render(
            SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = true },
        )!!.bitmap.asAndroidBitmap()

        // Verify tight pixel parity on Tier 1 and Tier 2 solid interiors & clipped exterior.
        for ((label, pt) in listOf(
            "procArith" to (40 to 40),
            "twoInputArith" to (120 to 40),
            "subregionTileInside" to (40 to 120),
            "subregionTileOutsideClip" to (2 to 82),
        )) {
            val a = accelerated.getPixel(pt.first, pt.second)
            val s = software.getPixel(pt.first, pt.second)
            for (ch in listOf(
                abs(Color.alpha(a) - Color.alpha(s)),
                abs(Color.red(a) - Color.red(s)),
                abs(Color.green(a) - Color.green(s)),
                abs(Color.blue(a) - Color.blue(s)),
            )) {
                assertTrue(
                    "$label at $pt diff=$ch (accel=${a.toUInt().toString(16)}, sw=${s.toUInt().toString(16)})",
                    ch <= 3,
                )
            }
        }

        // Verify exact coordinate/channel parity on non-procedural feDisplacementMap over smooth gradient interior.
        var maxDispDiff = 0
        for (y in 96 until 144) {
            for (x in 96 until 144) {
                val a = accelerated.getPixel(x, y)
                val s = software.getPixel(x, y)
                maxDispDiff = maxOf(
                    maxDispDiff,
                    abs(Color.alpha(a) - Color.alpha(s)),
                    abs(Color.red(a) - Color.red(s)),
                    abs(Color.green(a) - Color.green(s)),
                    abs(Color.blue(a) - Color.blue(s)),
                )
            }
        }
        assertTrue("Expected non-procedural displacement GPU/CPU interior parity <= 4, got $maxDispDiff", maxDispDiff <= 4)
    }

    @Test
    fun directHardwareCanvasDrawUsesRenderNodeCacheAndTwoTierGpuFilters() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="128" height="128" viewBox="0 0 128 128">
              <defs>
                <filter id="twoArith" x="0" y="0" width="100%" height="100%">
                  <feOffset in="SourceGraphic" dx="6" dy="6" result="s"/>
                  <feComposite in="SourceGraphic" in2="s" operator="arithmetic" k1="0" k2="0.5" k3="0.5" k4="0"/>
                </filter>
              </defs>
              <a id="btn" href="#btn">
                <rect x="16" y="16" width="96" height="96" fill="#d04020" filter="url(#twoArith)"/>
              </a>
            </svg>
        """.trimIndent().encodeToByteArray()

        val document = parseSvgDocument(svg)!!
        val options = SvgRenderOptions { maxRasterScale = 1f }
        val t2Before = androidTier2FilterExecutions

        val renderer = HardwareRenderer().apply {
            isOpaque = false
        }
        val firstBitmap: AndroidBitmap
        val secondBitmap: AndroidBitmap
        try {
            firstBitmap = renderFrame(renderer, 128, 128) { composeCanvas ->
                val outcome = document.drawResult(composeCanvas, Size(128f, 128f), options)
                assertTrue("First direct draw failed: $outcome", outcome is SvgResult.Success)
                assertEquals(1, (outcome as SvgResult.Success).value.size)
                assertEquals("#btn", outcome.value.single().href)
            }
            assertEquals(0, document.displayListCacheHits)
            assertEquals("Direct draw should execute Tier 2 GPU filter once", 1, androidTier2FilterExecutions - t2Before)

            // Second frame on the same window HardwareRenderer must hit cached RenderNode display list.
            secondBitmap = renderFrame(renderer, 128, 128) { composeCanvas ->
                val links = document.draw(composeCanvas, Size(128f, 128f), options)
                assertTrue("Second direct draw failed", links != null)
                assertEquals("#btn", SvgLinkRegion.hitTest(links!!, 64f, 64f)?.href)
            }
            assertEquals(1, document.displayListCacheHits)
            assertEquals("Cached RenderNode replay must not re-run filter executor", 1, androidTier2FilterExecutions - t2Before)

            // clearCache() must release the cached RenderNode so the next draw records and executes Tier 2 again.
            document.clearCache()
            val thirdBitmap = renderFrame(renderer, 128, 128) { composeCanvas ->
                assertTrue(document.drawResult(composeCanvas, Size(128f, 128f), options).isSuccess)
            }
            thirdBitmap.recycle()
            assertEquals(1, document.displayListCacheHits)
            assertEquals("Post-clearCache draw should re-run Tier 2 filter executor", 2, androidTier2FilterExecutions - t2Before)
            assertEquals(SvgSize(128, 128), document.measureLayoutSize(options))
            assertEquals(SvgRect(16f, 16f, 96f, 96f), document.measureElementBounds("btn", options))
        } finally {
            renderer.destroy()
        }

        val software = document.render(
            SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = true },
        )!!.bitmap.asAndroidBitmap()

        // Compare first draw, cached replay, and software reference at the overlapped interior (64, 64).
        val p1 = firstBitmap.getPixel(64, 64)
        val p2 = secondBitmap.getPixel(64, 64)
        val sw = software.getPixel(64, 64)
        assertEquals("Cached RenderNode replay must match first direct draw identically", p1, p2)
        for (ch in listOf(
            abs(Color.alpha(p1) - Color.alpha(sw)),
            abs(Color.red(p1) - Color.red(sw)),
            abs(Color.green(p1) - Color.green(sw)),
            abs(Color.blue(p1) - Color.blue(sw)),
        )) {
            assertTrue("Direct GPU draw vs software diff=$ch (gpu=${p1.toUInt().toString(16)}, sw=${sw.toUInt().toString(16)})", ch <= 3)
        }
        firstBitmap.recycle()
        secondBitmap.recycle()
    }

    @Test
    fun aSoftwareDrawDoesNotEvictTheHardwareRecording() {
        val document = parseSvgDocumentResult("""<svg width="16" height="16"><rect width="16" height="16" fill="red"/></svg>""").getOrThrow()
        val renderer = HardwareRenderer().apply { isOpaque = false }
        val software = AndroidBitmap.createBitmap(16, 16, AndroidBitmap.Config.ARGB_8888)
        val size = Size(16f, 16f)
        try {
            val result = renderFrame(renderer, 32, 16) { canvas ->
                document.drawResult(canvas, size).getOrThrow()
                document.drawResult(ComposeCanvas(android.graphics.Canvas(software)), size).getOrThrow()
                canvas.translate(16f, 0f)
                document.drawResult(canvas, size).getOrThrow()
                document.clearCache()
            }
            try {
                assertEquals(Color.RED, software.getPixel(8, 8))
                assertEquals(Color.RED, result.getPixel(8, 8))
                assertEquals(Color.RED, result.getPixel(24, 8))
                assertEquals(1, document.displayListCacheHits)
            } finally {
                result.recycle()
            }
        } finally {
            software.recycle()
            renderer.destroy()
        }
    }

    @Test
    fun submittedNodesSurviveAutoCallbacksClearAndEvictionUntilTheParentFrameRenders() {
        val external = parseSvgDocument("""
            <?xml-stylesheet type="text/css" href="theme.css"?>
            <svg xmlns="http://www.w3.org/2000/svg" width="16" height="16">
              <rect width="16" height="16"/>
            </svg>
        """.trimIndent())!!
        var loads = 0
        val options = SvgRenderOptions {
            styleSheetLoader = SvgStyleSheetLoader {
                if (loads++ == 0) "rect { fill: red }" else "rect { fill: blue }"
            }
        }
        val cached = parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="16" height="16">
              <rect width="16" height="16" fill="currentColor"/>
            </svg>
        """.trimIndent())!!
        val colors = intArrayOf(Color.RED, Color.BLUE, Color.GREEN, Color.YELLOW, Color.MAGENTA, Color.CYAN, Color.BLACK, Color.WHITE)
        val renderer = HardwareRenderer().apply { isOpaque = false }
        try {
            val bitmap = renderFrame(renderer, colors.size * 16, 16) { canvas ->
                val size = Size(16f, 16f)
                repeat(2) {
                    assertTrue(external.drawResult(canvas, size, options).isSuccess)
                    canvas.translate(16f, 0f)
                }
                for (i in 2 until colors.size) {
                    val tint = SvgRenderOptions { currentColor = ComposeColor(colors[i]) }
                    assertTrue(cached.drawResult(canvas, size, tint).isSuccess)
                    if (i == 2) cached.clearCache()
                    canvas.translate(16f, 0f)
                }
            }
            try {
                assertEquals(2, loads)
                for (i in colors.indices) assertEquals("Tile $i", colors[i], bitmap.getPixel(16 * i + 8, 8))
            } finally {
                bitmap.recycle()
            }
        } finally {
            renderer.destroy()
        }
    }

    @Test
    fun directFilterHonorsExplicitAndInheritedZeroResolution() {
        val renderer = HardwareRenderer().apply { isOpaque = false }
        try {
            // A 32×32 flood is below the offscreen GPU threshold. Only a direct draw can run Tier 1.
            for (id in listOf("on", "off", "inherited")) {
                val document = parseSvgDocument("""
                    <svg xmlns="http://www.w3.org/2000/svg" width="32" height="32">
                      <filter id="on" x="0" y="0" width="100%" height="100%"><feFlood flood-color="red"/></filter>
                      <filter id="off" href="#on" filterRes="0"/>
                      <filter id="inherited" href="#off"/>
                      <rect width="32" height="32" filter="url(#$id)"/>
                    </svg>
                """.trimIndent())!!
                val before = androidTier1FilterExecutions
                val bitmap = renderFrame(renderer, 32, 32) { canvas ->
                    assertTrue(document.drawResult(canvas, Size(32f, 32f)).isSuccess)
                }
                try {
                    assertEquals(id, if (id == "on") Color.RED else Color.TRANSPARENT, bitmap.getPixel(16, 16))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        assertEquals(id, if (id == "on") 1 else 0, androidTier1FilterExecutions - before)
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        } finally {
            renderer.destroy()
        }
    }

    @Test
    fun linearRgbCompositingAppliesToHardwareDraw() {
        val document = parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="32" height="32">
              <g color-interpolation="linearRGB">
                <rect width="32" height="32" fill="black"/>
                <rect width="32" height="32" fill="white" opacity="0.5"/>
              </g>
            </svg>
        """.trimIndent())!!
        val renderer = HardwareRenderer().apply { isOpaque = false }
        try {
            val bitmap = renderFrame(renderer, 32, 32) { canvas ->
                assertTrue(document.drawResult(canvas, Size(32f, 32f)).isSuccess)
            }
            try {
                assertEquals(Color.rgb(188, 188, 188), bitmap.getPixel(16, 16))
            } finally {
                bitmap.recycle()
            }
        } finally {
            renderer.destroy()
        }
    }

    @Test
    fun fractionalFilterOriginsKeepTheLastIntersectingDeviceColumn() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val renderer = HardwareRenderer().apply { isOpaque = false }
        try {
            // After +64, the red sample is at x=96.5. Only [.75,96.75) contains that center.
            // The short surface is below the offscreen GPU threshold. A fractional sample clip
            // needs the CPU path offscreen, but still supports Tier 1 when drawn directly.
            for (height in listOf(32, 96)) for (origin in listOf("0", ".75")) {
                val document = parseSvgDocument("""
                    <svg xmlns="http://www.w3.org/2000/svg" width="128" height="$height">
                      <filter id="f" filterUnits="userSpaceOnUse" x="$origin" y="0" width="96" height="$height">
                        <feOffset dx="64"/><feOffset dx="-64"/>
                      </filter>
                      <g filter="url(#f)">
                        <rect x="16" width="1" height="$height" fill="lime"/>
                        <rect x="32" width="1" height="$height" fill="red"/>
                        <rect x="33" width="1" height="$height" fill="blue"/>
                      </g>
                    </svg>
                """.trimIndent())!!
                val options = SvgRenderOptions { maxRasterScale = 1f }
                val before = androidTier1FilterExecutions
                val direct = renderFrame(renderer, 128, height) { canvas ->
                    document.drawResult(canvas, Size(128f, height.toFloat()), options).getOrThrow()
                }
                val raster = document.render(options)!!.bitmap.asAndroidBitmap()
                val software = document.render(SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = true })!!.bitmap.asAndroidBitmap()
                try {
                    assertEquals(if (height == 96 && origin == "0") 2 else 1, androidTier1FilterExecutions - before)
                    for (bitmap in listOf(direct, raster, software)) {
                        assertEquals(Color.GREEN, bitmap.getPixel(16, 16))
                        assertEquals(Color.TRANSPARENT, bitmap.getPixel(31, 16))
                        assertEquals("x=$origin", if (origin == "0") Color.TRANSPARENT else Color.RED, bitmap.getPixel(32, 16))
                        assertEquals(Color.TRANSPARENT, bitmap.getPixel(33, 16))
                    }
                } finally {
                    direct.recycle()
                    raster.recycle()
                    software.recycle()
                }
            }
        } finally {
            renderer.destroy()
        }
    }

    @Test
    fun convolutionWrapAndTilePeriodExcludeFractionalAllocationPadding() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val renderer = HardwareRenderer().apply { isOpaque = false }
        try {
            fun check(origin: String, width: Int, height: Int, primitives: String, source: String, red: Int, clear: Int) {
                val document = parseSvgDocument("""
                    <svg xmlns="http://www.w3.org/2000/svg" width="96" height="64">
                      <filter id="f" filterUnits="userSpaceOnUse" x="$origin" y="0" width="$width" height="$height">
                        $primitives
                      </filter>
                      <g filter="url(#f)">$source</g>
                    </svg>
                """.trimIndent())!!
                val options = SvgRenderOptions { maxRasterScale = 1f }
                val direct = renderFrame(renderer, 96, 64) { canvas ->
                    document.drawResult(canvas, Size(96f, 64f), options).getOrThrow()
                }
                val raster = document.render(options)!!.bitmap.asAndroidBitmap()
                val software = document.render(SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = true })!!.bitmap.asAndroidBitmap()
                try {
                    for (bitmap in listOf(direct, raster, software)) {
                        assertEquals(primitives, Color.RED, bitmap.getPixel(red, 2))
                        assertEquals(primitives, Color.TRANSPARENT, bitmap.getPixel(clear, 2))
                    }
                } finally {
                    direct.recycle()
                    raster.recycle()
                    software.recycle()
                }
            }
            check(".75", 6, 4,
                """<feConvolveMatrix order="5 1" targetX="0" kernelMatrix="1 0 0 0 0" edgeMode="wrap"/>""",
                """<rect x="3" width="1" height="4" fill="red"/>""", red = 5, clear = 6)
            val stripe = """<rect x="3.75" width="2" height="64" fill="red"/>"""
            check(".75", 16, 4, """<feOffset x="1.75" width="4"/><feTile/>""", stripe, red = 12, clear = 10)
            // With an integral outer region large enough for Tier 2, a fractional input period
            // must still repeat after 9 units, not two rounded allocation widths.
            check("0", 96, 64, """<feOffset x="1.75" width="4.5"/><feTile/>""", stripe, red = 13, clear = 11)
        } finally {
            renderer.destroy()
        }
    }

    @Test
    fun fusedArithmeticSquaresFilterChannelsBeforeDisplayConversion() {
        if (Build.VERSION.SDK_INT < 34) return
        for (space in listOf("sRGB", "linearRGB")) {
            val document = parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="96" height="96">
                  <filter id="square" filterUnits="userSpaceOnUse" x="0" y="0" width="64" height="64">
                    <feComposite in="SourceGraphic" in2="SourceGraphic" operator="arithmetic" k1="1"
                                 color-interpolation-filters="$space"/>
                  </filter>
                  <g filter="url(#square)">
                    <rect width="64" height="32" fill="lime"/>
                    <rect y="32" width="64" height="32" fill="#808080"/>
                  </g>
                  <rect x="64" width="32" height="64" fill="lime"/>
                </svg>
            """.trimIndent())!!
            val gray = if (space == "sRGB") 64 else 61
            fun check(bitmap: AndroidBitmap, target: ColorSpace.Named) {
                val label = "$target / $space"
                val lime = bitmap.getPixel(80, 16)
                // Squaring (0,1,0) preserves lime. Squaring its P3 representation instead does not.
                assertEquals(label, target == ColorSpace.Named.DISPLAY_P3, Color.red(lime) > 100)
                assertEquals(label, lime, bitmap.getPixel(32, 16))
                assertEquals(label, Color.rgb(gray, gray, gray), bitmap.getPixel(32, 48))
            }
            for (software in listOf(true, false)) {
                val bitmap = document.render(SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = software })!!.bitmap.asAndroidBitmap()
                try {
                    check(bitmap, ColorSpace.Named.SRGB)
                } finally {
                    bitmap.recycle()
                }
            }
            for (target in listOf(ColorSpace.Named.SRGB, ColorSpace.Named.DISPLAY_P3)) {
                val before = androidTier2FilterExecutions
                val root = RenderNode("Arithmetic").apply { setPosition(0, 0, 96, 96) }
                val recording = root.beginRecording(96, 96)
                try {
                    recording.drawColor(Color.TRANSPARENT, android.graphics.BlendMode.SRC)
                    document.drawResult(ComposeCanvas(recording), Size(96f, 96f), SvgRenderOptions {
                        displayListCachePolicy = SvgDisplayListCachePolicy.Disabled
                    }).getOrThrow()
                } finally {
                    root.endRecording()
                }
                assertEquals(1, androidTier2FilterExecutions - before)
                val bitmap = WideGamutTarget.render(root, target)
                try {
                    check(bitmap, target)
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }

    @Test
    fun fusedDisplacementUsesFilterChannelsRatherThanDisplayP3Coordinates() {
        if (Build.VERSION.SDK_INT < 34) return
        for (space in listOf("sRGB", "linearRGB")) for (map in listOf("SourceGraphic", "flood", "faint")) {
            val field = when (map) {
                "flood" -> """<feFlood flood-color="lime" result="flood"/>"""
                "faint" -> """<feFlood flood-color="#800000" flood-opacity=".004" result="faint"/>"""
                else -> ""
            }
            val document = parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="96" height="96">
                  <filter id="f" filterUnits="userSpaceOnUse" x="0" y="0" width="96" height="96">
                    $field
                    <feDisplacementMap in="SourceGraphic" in2="$map" scale="32"
                        xChannelSelector="R" yChannelSelector="A" color-interpolation-filters="$space"/>
                  </filter>
                  <g filter="url(#f)">
                    <rect x="16" width="80" height="48" fill="lime"/>
                    <rect x="16" y="48" width="80" height="48" fill="#80ff00"/>
                  </g>
                </svg>
            """.trimIndent())!!
            // Each hardware renderer owns its own display list and can release it on close.
            for (target in listOf(ColorSpace.Named.SRGB, ColorSpace.Named.DISPLAY_P3)) {
                val tier1 = androidTier1FilterExecutions
                val tier2 = androidTier2FilterExecutions
                val root = RenderNode("Displacement").apply { setPosition(0, 0, 96, 96) }
                val recording = root.beginRecording(96, 96)
                try {
                    recording.drawColor(Color.TRANSPARENT, android.graphics.BlendMode.SRC)
                    document.drawResult(ComposeCanvas(recording), Size(96f, 96f), SvgRenderOptions {
                        displayListCachePolicy = SvgDisplayListCachePolicy.Disabled
                    }).getOrThrow()
                } finally {
                    root.endRecording()
                }
                if (map == "SourceGraphic") assertEquals(1, androidTier2FilterExecutions - tier2)
                else assertEquals(1, androidTier1FilterExecutions - tier1)
                val bitmap = WideGamutTarget.render(root, target)
                try {
                    val label = "$target / $space / $map; edge=" + listOf(8, 16, 24, 31, 32, 40).joinToString {
                        bitmap.getPixel(it, 24).toUInt().toString(16)
                    }
                    if (map == "faint") {
                        // An 8-bit premultiplied map would make red 1/1, shifting the left edge to 0.
                        assertEquals(label, 0, Color.alpha(bitmap.getPixel(8, 24)))
                        assertEquals(label, if (space == "sRGB") 255 else 0, Color.alpha(bitmap.getPixel(16, 24)))
                    } else {
                        // Lime's stored P3 red is nonzero but the displacement channel must be zero.
                        assertEquals(label, 0, Color.alpha(bitmap.getPixel(24, 24)))
                        assertEquals(label, 0, Color.alpha(bitmap.getPixel(31, 24)))
                    }
                    assertEquals(label, 255, Color.alpha(bitmap.getPixel(32, 24)))
                    assertEquals(label, target == ColorSpace.Named.DISPLAY_P3, Color.red(bitmap.getPixel(40, 24)) > 100)
                    // 128/255 produces almost no displacement in sRGB but about -9px in linearRGB.
                    val visible = map != "flood" && space == "sRGB"
                    assertEquals(label, if (visible) 255 else 0, Color.alpha(bitmap.getPixel(21, 64)))
                    assertEquals(label, 255, Color.alpha(bitmap.getPixel(40, 64)))
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }

    @Test
    fun tierTwoUsesDeclaredDimensionsAndClipsStraightFloodDisplacement() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        fun check(primitives: String, clear: Int, vararg painted: Int) {
            val document = parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="96" height="96">
                  <filter id="f" filterUnits="userSpaceOnUse" x="0" y="0" width="96" height="96" color-interpolation-filters="sRGB">
                    $primitives
                  </filter>
                  <rect x="44" width="8" height="96" fill="lime" filter="url(#f)"/>
                </svg>
            """.trimIndent())!!
            val before = androidTier2FilterExecutions
            val bitmap = document.render(SvgRenderOptions { maxRasterScale = 1f })!!.bitmap.asAndroidBitmap()
            try {
                assertEquals(1, androidTier2FilterExecutions - before)
                assertEquals(primitives, Color.TRANSPARENT, bitmap.getPixel(clear, 48))
                for (x in painted) assertEquals(primitives, Color.GREEN, bitmap.getPixel(x, 48))
            } finally {
                bitmap.recycle()
            }
        }
        check("""<feFlood x="-48" width="96" flood-color="lime"/><feOffset x="0" dx="48"/>""", 24, 72)
        // The field is transparent black past x=56, so a second stripe appears at x=64.
        val displacement = """
            <feFlood width="56" flood-color="#800000" flood-opacity=".004" result="m"/>
            <feDisplacementMap in="SourceGraphic" in2="m" scale="32" xChannelSelector="R" yChannelSelector="R"/>
        """
        check(displacement, 32, 48, 64)
    }

    // Keep the API 34 RenderResult callback off the class JUnit reflects on older releases.
    @android.annotation.TargetApi(34)
    private object WideGamutTarget {
        fun render(root: RenderNode, target: ColorSpace.Named): AndroidBitmap {
            val usage = HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
            HardwareBuffer.create(96, 96, HardwareBuffer.RGBA_8888, 1, usage).use { buffer ->
                HardwareBufferRenderer(buffer).use { renderer ->
                    renderer.setContentRoot(root)
                    val done = CompletableFuture<HardwareBufferRenderer.RenderResult>()
                    renderer.obtainRenderRequest().setColorSpace(ColorSpace.get(target)).draw({ it.run() }) { done.complete(it) }
                    val result = done.get(5, TimeUnit.SECONDS)
                    result.fence.use { assertTrue(it.await(Duration.ofSeconds(5))) }
                    assertEquals(HardwareBufferRenderer.RenderResult.SUCCESS, result.status)
                }
                // Label the raw bytes as sRGB so getPixel does not convert them back from P3.
                val hw = checkNotNull(AndroidBitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB)))
                try {
                    return checkNotNull(hw.copy(AndroidBitmap.Config.ARGB_8888, false))
                } finally {
                    hw.recycle()
                }
            }
        }
    }

    @Test
    fun spatialFiltersCannotBringClippedPixelsBackIntoTheFilterRegion() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val renderer = HardwareRenderer().apply { isOpaque = false }
        try {
            for (subregion in listOf("", "x=\"0\" y=\"0\" width=\"64\" height=\"96\"")) {
                val document = parseSvgDocument("""
                    <svg xmlns="http://www.w3.org/2000/svg" width="96" height="96">
                      <filter id="f" filterUnits="userSpaceOnUse" x="0" y="0" width="96" height="96">
                        <feOffset dx="32" $subregion/>
                        <feOffset dx="-32" x="0" y="0" width="96" height="96"/>
                      </filter>
                      <g filter="url(#f)">
                        <rect x="8" width="16" height="96" fill="blue"/>
                        <rect x="40" width="16" height="96" fill="lime"/>
                        <rect x="72" width="16" height="96" fill="red"/>
                      </g>
                    </svg>
                """.trimIndent())!!
                val options = SvgRenderOptions { maxRasterScale = 1f }
                val before = androidTier1FilterExecutions
                val direct = renderFrame(renderer, 96, 96) { canvas ->
                    assertTrue(document.drawResult(canvas, Size(96f, 96f), options).isSuccess)
                }
                val raster = document.render(options)!!.bitmap.asAndroidBitmap()
                try {
                    if (subregion.isEmpty()) assertEquals(2, androidTier1FilterExecutions - before)
                    for (bitmap in listOf(direct, raster)) {
                        assertEquals(Color.BLUE, bitmap.getPixel(16, 48))
                        assertEquals(if (subregion.isEmpty()) Color.GREEN else Color.TRANSPARENT, bitmap.getPixel(48, 48))
                        assertEquals(Color.TRANSPARENT, bitmap.getPixel(80, 48))
                    }
                } finally {
                    raster.recycle()
                    direct.recycle()
                }
            }
        } finally {
            renderer.destroy()
        }
    }

    @Test
    fun blurAndShadowEdgesUseDeviceSigmaIncludingZeroAxesAndSmallDeviations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val renderer = HardwareRenderer().apply { isOpaque = false }
        val options = SvgRenderOptions { maxRasterScale = 1f }
        val software = SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = true }
        fun checkEdges(filter: String, space: String = "sRGB", tier: Int = 1, gaussian: Double? = null) {
            val css = !filter.startsWith('<')
            val defs = if (css) "" else """
                <filter id="edge" filterUnits="userSpaceOnUse" x="0" y="0" width="192" height="128"
                        color-interpolation-filters="$space">$filter</filter>
            """
            val document = parseSvgDocument("""
                <svg xmlns="http://www.w3.org/2000/svg" width="192" height="128">
                  <defs>$defs</defs>
                  <rect x="56" y="32" width="80" height="64" fill="red" filter="${if (css) filter else "url(#edge)"}"/>
                </svg>
            """.trimIndent())!!
            val t1 = androidTier1FilterExecutions
            val t2 = androidTier2FilterExecutions
            val direct = renderFrame(renderer, 192, 128) { canvas ->
                assertTrue(document.drawResult(canvas, Size(192f, 128f), options).isSuccess)
            }
            val raster = document.render(options)!!.bitmap.asAndroidBitmap()
            val reference = document.render(software)!!.bitmap.asAndroidBitmap()
            try {
                if (!css) {
                    assertEquals(filter, if (tier == 1) 2 else 0, androidTier1FilterExecutions - t1)
                    assertEquals(filter, if (tier == 2) 2 else 0, androidTier2FilterExecutions - t2)
                }
                for (bitmap in listOf(direct, raster)) {
                    // At the switch to the SVG three-box approximation, use the normalized Gaussian
                    // itself as the HWUI oracle. Its outermost tap is nonzero even when the boxes end sooner.
                    fun checkSample(x: Int, y: Int) {
                        val expected = if (gaussian == null) Color.alpha(reference.getPixel(x, y)) else {
                            val radius = ceil(3 * gaussian).toInt()
                            val distance = maxOf(56 - x, 32 - y)
                            fun weight(i: Int) = exp(-0.5 * i * i / (gaussian * gaussian))
                            val total = (-radius..radius).sumOf(::weight)
                            (255 * (distance..radius).sumOf(::weight) / total).roundToInt()
                        }
                        val actual = Color.alpha(bitmap.getPixel(x, y))
                        val tolerance = if (tier == 0 || expected == 0) 0 else 10
                        assertTrue("$filter at ($x,$y): expected $expected, got $actual", abs(expected - actual) <= tolerance)
                    }
                    for (distance in intArrayOf(1, 2, 6, 11, 16)) {
                        checkSample(56 - distance, 64)
                        checkSample(96, 32 - distance)
                    }
                    if (filter == """<feGaussianBlur stdDeviation="10 0"/>""") {
                        assertEquals(0, Color.alpha(bitmap.getPixel(96, 31)))
                        assertTrue(Color.alpha(bitmap.getPixel(55, 64)) in 1..127)
                    }
                    if (filter == """<feGaussianBlur stdDeviation="0 10"/>""") {
                        assertEquals(0, Color.alpha(bitmap.getPixel(55, 64)))
                        assertTrue(Color.alpha(bitmap.getPixel(96, 31)) in 1..127)
                    }
                    if (filter == "blur(10px)") {
                        val transition = (24..87).count { Color.alpha(bitmap.getPixel(it, 64)) in 26..229 }
                        assertTrue("10%-90% Gaussian transition was $transition px", transition in 23..29)
                    }
                }
            } finally {
                direct.recycle()
                raster.recycle()
                reference.recycle()
            }
        }
        try {
            checkEdges("""<feGaussianBlur stdDeviation="2"/>""", gaussian = 2.0)
            for (sigma in listOf("10", "10 0", "0 10")) {
                checkEdges("""<feGaussianBlur stdDeviation="$sigma"/>""")
            }
            checkEdges("""<feGaussianBlur stdDeviation="0 0"/>""", tier = 0)
            checkEdges("""<feGaussianBlur stdDeviation="0.25 0"/>""", tier = 0)
            checkEdges("""<feDropShadow stdDeviation="0.5" dx="0" dy="0"/>""", tier = 0)
            checkEdges("""<feDropShadow stdDeviation="10" dx="0" dy="0"/>""")
            checkEdges("blur(10px)")
            checkEdges("drop-shadow(0px 0px 10px red)")
            checkEdges("blur(0.33333334px)", tier = 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val crop = "x='40' y='12' width='112' height='104'"
                checkEdges("""<feGaussianBlur stdDeviation="10" $crop/>""", tier = 2)
                checkEdges("""<feDropShadow stdDeviation="10" dx="0" dy="0" $crop/>""", "linearRGB", tier = 2)
            }
        } finally {
            renderer.destroy()
        }
    }

    @Test
    fun tierTwoResolverCanRenderOnAnotherThreadAndIsNeverRetriedOnFailure() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val outer = parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="96" height="96">
              <filter id="mix" filterUnits="userSpaceOnUse" x="0" y="0" width="96" height="96">
                <feOffset dx="8" result="shift"/>
                <feComposite in="SourceGraphic" in2="shift" operator="arithmetic" k2="0.5" k3="0.5"/>
              </filter>
              <g filter="url(#mix)"><a href="#image"><image href="tile.svg" width="96" height="96"/></a></g>
            </svg>
        """.trimIndent())!!
        val inner = parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="96" height="96">
              <filter id="tile" x="0" y="0" width="100%" height="100%"><feFlood flood-color="blue"/></filter>
              <rect width="96" height="96" filter="url(#tile)"/>
            </svg>
        """.trimIndent())!!
        val renderer = HardwareRenderer().apply { isOpaque = false }
        val worker = Executors.newSingleThreadExecutor()
        var loads = 0
        val options = SvgRenderOptions {
            imageResolver = SvgImageResolver {
                loads++
                val color = worker.submit<Int> {
                    val image = inner.render(SvgRenderOptions { maxRasterScale = 1f })!!.bitmap.asAndroidBitmap()
                    try {
                        image.getPixel(48, 48)
                    } finally {
                        image.recycle()
                    }
                }.get(10, TimeUnit.SECONDS)
                val rgb = (color and 0xffffff).toString(16).padStart(6, '0')
                SvgImageResource("image/svg+xml", """
                    <svg xmlns="http://www.w3.org/2000/svg" width="96" height="96">
                      <rect width="96" height="96" fill="#$rgb"/>
                    </svg>
                """.trimIndent().encodeToByteArray())
            }
        }
        try {
            val t1 = androidTier1FilterExecutions
            val t2 = androidTier2FilterExecutions
            val bitmap = renderFrame(renderer, 96, 96) { canvas ->
                var rejected = 0
                val failure = outer.drawResult(canvas, Size(96f, 96f), SvgRenderOptions {
                    imageResolver = SvgImageResolver {
                        rejected++
                        throw IllegalArgumentException("Resource rejected")
                    }
                })
                assertTrue("Callback error must not be treated as a GPU miss: $failure", failure is SvgResult.Failure)
                assertEquals(1, rejected)
                val links = outer.drawResult(canvas, Size(96f, 96f), options).getOrThrow()
                assertEquals("#image", links.single().href)
            }
            try {
                assertEquals(1, loads)
                assertEquals(1, androidTier1FilterExecutions - t1)
                assertEquals(1, androidTier2FilterExecutions - t2)
                assertEquals(Color.BLUE, bitmap.getPixel(48, 48))
                assertTrue(Color.alpha(bitmap.getPixel(4, 48)) in 127..128)
            } finally {
                bitmap.recycle()
            }
        } finally {
            worker.shutdownNow()
            renderer.destroy()
        }
    }

    @Test
    fun svgPainterAndCurrentColorWorkOnAndroidCanvas() {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="40" height="20" viewBox="0 0 40 20">
              <rect x="0" y="0" width="30" height="20" fill="currentColor"/>
              <rect x="10" y="0" width="30" height="20" fill="currentColor"/>
            </svg>
        """.trimIndent()
        val doc = parseSvgDocument(svg)!!
        val painter = SvgPainter(doc, SvgRenderOptions { currentColor = ComposeColor(0xffff0000) })
        assertEquals(Size(40f, 20f), painter.intrinsicSize)

        fun renderWith(alpha: Float = 1f, filter: ColorFilter? = null): AndroidBitmap {
            val bmp = AndroidBitmap.createBitmap(40, 20, AndroidBitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(
                density = Density(1f),
                layoutDirection = LayoutDirection.Ltr,
                canvas = ComposeCanvas(android.graphics.Canvas(bmp)),
                size = Size(40f, 20f),
            ) {
                with(painter) { draw(size, alpha = alpha, colorFilter = filter) }
            }
            return bmp
        }

        val half = renderWith(alpha = 0.5f)
        val tinted = renderWith(filter = ColorFilter.tint(ComposeColor.Blue))
        try {
            val leftAlpha = Color.alpha(half.getPixel(5, 10))
            val overlapAlpha = Color.alpha(half.getPixel(20, 10))
            assertTrue("Expected ~0.5 group alpha, got $leftAlpha", leftAlpha in 126..130)
            assertEquals("Overlapping rects must composite as a single group", leftAlpha, overlapAlpha)
            assertEquals(Color.BLUE, tinted.getPixel(20, 10))
        } finally {
            half.recycle()
            tinted.recycle()
        }

        // Verify XHTML double outline and SVG 2 §15.6 pointer-events="all" on hidden <a> on Android as well.
        val boundarySvg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="60" height="60">
              <a href="#hitHidden" visibility="hidden" pointer-events="all">
                <rect x="0" y="0" width="20" height="20" fill="red"/>
              </a>
              <foreignObject x="0" y="0" width="60" height="60">
                <div xmlns="http://www.w3.org/1999/xhtml"
                     style="margin: 15px; width: 30px; height: 30px; outline: 9px double #0000ff;"></div>
              </foreignObject>
            </svg>
        """.trimIndent()
        val boundaryRaster = renderSvgImage(boundarySvg, renderOptions = SvgRenderOptions { maxRasterScale = 1f })!!
        assertEquals("#hitHidden", boundaryRaster.hitTest(10f, 10f)?.href)
        val boundaryBmp = boundaryRaster.bitmap.asAndroidBitmap()
        assertEquals(Color.BLUE, boundaryBmp.getPixel(30, 7))
        assertEquals(Color.TRANSPARENT, boundaryBmp.getPixel(30, 10))
        assertEquals(Color.BLUE, boundaryBmp.getPixel(30, 13))

        // Verify Android Minikin + Paint both respect font-synthesis: none / weight / style on a static 400 upright TTF.
        val fontBytes = android.util.Base64.decode(ANDROID_SQUARE_PERIOD_FONT, android.util.Base64.DEFAULT)
        val resolver = SvgFontResolver { family, _, _ ->
            fontBytes.takeIf { family.equals("Kanvas Test", ignoreCase = true) }
        }
        fun renderGlyph(css: String): IntArray {
            val glyphSvg = """
                <svg xmlns="http://www.w3.org/2000/svg" width="32" height="32">
                  <style>text { font-family: 'Kanvas Test'; font-size: 20px; $css }</style>
                  <text x="6" y="26">.</text>
                </svg>
            """.trimIndent()
            val bmp = renderSvgImage(
                glyphSvg,
                renderOptions = SvgRenderOptions { maxRasterScale = 1f; fontResolver = resolver },
            )!!.bitmap.asAndroidBitmap()
            val out = IntArray(32 * 32)
            bmp.getPixels(out, 0, 32, 0, 0, 32, 32)
            return out
        }
        val regular = renderGlyph("font-weight: 400; font-style: normal;")
        val synthBoth = renderGlyph("font-weight: 700; font-style: italic;")
        val synthNone = renderGlyph("font-weight: 700; font-style: italic; font-synthesis: none;")
        val synthWeight = renderGlyph("font-weight: 700; font-style: italic; font-synthesis: weight;")
        val regularBold = renderGlyph("font-weight: 700; font-style: normal;")
        val synthStyle = renderGlyph("font-weight: 700; font-style: italic; font-synthesis: style;")
        val regularItalic = renderGlyph("font-weight: 400; font-style: italic;")

        assertTrue("Default auto synthesis must embolden/shear on Android", !regular.contentEquals(synthBoth))
        assertTrue("font-synthesis: none must suppress Minikin & Paint synthesis on Android", regular.contentEquals(synthNone))
        assertTrue("font-synthesis: weight must embolden without italic shear on Android", regularBold.contentEquals(synthWeight))
        assertTrue("font-synthesis: style must shear without fake bold on Android", regularItalic.contentEquals(synthStyle))
    }

    @Test
    fun rotatedFilteredGroupAndReusableAgslTemplatesMatchSoftwareOnHardwareCanvas() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

        // Exercises:
        // 1. Rotated & flipped Tier 1 SVG filter + CSS filter via drawDirectLocalOnHardwareCanvas
        // 2. Two distinct feColorMatrix (linearRGB) & anisotropic feMorphology (radiusX != radiusY)
        //    in the same display list verifying zero uniform clobbering across reusable RuntimeShader templates
        // 3. Repeated Tier 2 offscreen passes reusing SharedOffscreenHardwareRenderer across different sizes
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="160" height="160" viewBox="0 0 160 160">
              <defs>
                <filter id="rotBlur" x="-25%" y="-25%" width="150%" height="150%">
                  <feGaussianBlur stdDeviation="2"/>
                </filter>
                <filter id="cmRed" x="0" y="0" width="100%" height="100%">
                  <feColorMatrix type="matrix" values="1 0 0 0 0  0 0 0 0 0  0 0 0 0 0  0 0 0 1 0"/>
                </filter>
                <filter id="cmBlue" x="0" y="0" width="100%" height="100%">
                  <feColorMatrix type="matrix" values="0 0 0 0 0  0 0 0 0 0  0 0 1 0 0  0 0 0 1 0"/>
                </filter>
                <filter id="morphAniso" x="-20%" y="-20%" width="140%" height="140%" color-interpolation-filters="sRGB">
                  <feMorphology operator="dilate" radius="4 1"/>
                </filter>
              </defs>
              <g transform="rotate(45 40 40)" filter="url(#rotBlur)">
                <rect x="20" y="20" width="40" height="40" fill="#ff0000"/>
              </g>
              <g transform="translate(160 0) scale(-1 1)" style="filter: blur(1.5px)">
                <rect x="20" y="20" width="40" height="40" fill="#00c040"/>
              </g>
              <rect x="10" y="90" width="40" height="40" fill="#ffffff" filter="url(#cmRed)"/>
              <rect x="60" y="90" width="40" height="40" fill="#ffffff" filter="url(#cmBlue)"/>
              <rect x="122" y="102" width="16" height="16" fill="#2040e0" filter="url(#morphAniso)"/>
            </svg>
        """.trimIndent().encodeToByteArray()

        val document = parseSvgDocument(svg)
        assertNotNull(document)
        val software = document!!.render(
            SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = true },
        )!!.bitmap.asAndroidBitmap()

        val hwRenderer = HardwareRenderer().apply { isOpaque = false }
        try {
            val t1Before = androidTier1FilterExecutions
            val hardware = renderFrame(hwRenderer, 160, 160) { composeCanvas ->
                val result = document.drawResult(
                    composeCanvas,
                    Size(160f, 160f),
                    SvgRenderOptions { softwareFiltering = false },
                )
                assertTrue("Direct hardware draw must succeed: $result", result is SvgResult.Success)
            }
            val t1Delta = androidTier1FilterExecutions - t1Before
            assertTrue("Expected rotated/anisotropic Tier 1 GPU executions, got $t1Delta", t1Delta >= 4)

            try {
                // Check solid centers of rotated blur, flipped blur, distinct color matrices, and anisotropic dilate.
                for ((label, pt) in listOf(
                    "rotBlurCenter" to (40 to 40),
                    "flippedBlurCenter" to (120 to 40),
                    "cmRedCenter" to (30 to 110),
                    "cmBlueCenter" to (80 to 110),
                    "morphAnisoHorizontalExpansion" to (119 to 110),
                    "morphAnisoVerticalNotExpandedByX" to (130 to 99),
                )) {
                    val a = hardware.getPixel(pt.first, pt.second)
                    val s = software.getPixel(pt.first, pt.second)
                    for (diff in listOf(
                        abs(Color.alpha(a) - Color.alpha(s)),
                        abs(Color.red(a) - Color.red(s)),
                        abs(Color.green(a) - Color.green(s)),
                        abs(Color.blue(a) - Color.blue(s)),
                    )) {
                        assertTrue(
                            "Mismatch at $label (${pt.first},${pt.second}): hw=0x${a.toUInt().toString(16)} sw=0x${s.toUInt().toString(16)}",
                            diff <= 12,
                        )
                    }
                }
            } finally {
                hardware.recycle()
            }
        } finally {
            hwRenderer.destroy()
        }

        // Stress SharedOffscreenHardwareRenderer reuse across multiple different filter dimensions.
        for (size in listOf(64, 96, 80)) {
            val multiPassSvg = """
                <svg xmlns="http://www.w3.org/2000/svg" width="$size" height="$size">
                  <defs>
                    <filter id="arith" filterUnits="userSpaceOnUse" x="0" y="0" width="$size" height="$size">
                      <feOffset in="SourceGraphic" dx="4" dy="4" result="s"/>
                      <feComposite in="SourceGraphic" in2="s" operator="arithmetic" k1="0" k2="0.5" k3="0.5" k4="0"/>
                    </filter>
                  </defs>
                  <rect x="4" y="4" width="${size - 8}" height="${size - 8}" fill="#40a0e0" filter="url(#arith)"/>
                </svg>
            """.trimIndent().encodeToByteArray()
            val before = androidTier2FilterExecutions
            val bmp = renderSvgImage(multiPassSvg, renderOptions = SvgRenderOptions { maxRasterScale = 1f })!!.bitmap.asAndroidBitmap()
            try {
                assertEquals("Tier 2 GPU execution at size $size", 1, androidTier2FilterExecutions - before)
                val center = bmp.getPixel(size / 2, size / 2)
                assertTrue("Expected opaque filtered output for size $size, got 0x${center.toUInt().toString(16)}", Color.alpha(center) > 240)
            } finally {
                bmp.recycle()
            }
        }
    }

    private fun renderFrame(
        renderer: HardwareRenderer,
        width: Int,
        height: Int,
        draw: (ComposeCanvas) -> Unit,
    ): AndroidBitmap {
        val usage = HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2, usage)
        try {
            val root = RenderNode("TestDirectRoot").apply {
                setPosition(0, 0, width, height)
                setClipToBounds(true)
            }
            val recording = root.beginRecording(width, height)
            try {
                draw(ComposeCanvas(recording))
            } finally {
                root.endRecording()
            }
            renderer.setSurface(reader.surface)
            renderer.setContentRoot(root)
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            val image = checkNotNull(reader.acquireNextImage()) { "HardwareRenderer produced no image frame" }
            try {
                val hb = checkNotNull(image.hardwareBuffer)
                try {
                    val hwBmp = checkNotNull(AndroidBitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB)))
                    try {
                        return checkNotNull(hwBmp.copy(AndroidBitmap.Config.ARGB_8888, false))
                    } finally {
                        hwBmp.recycle()
                    }
                } finally {
                    hb.close()
                }
            } finally {
                image.close()
            }
        } finally {
            renderer.setSurface(null)
            reader.close()
        }
    }
}

internal const val ANDROID_SQUARE_PERIOD_FONT =
    "AAEAAAAKAIAAAwAgT1MvMkUORbIAAAEoAAAAYGNtYXAADACBAAABkAAAADRnbHlmJAOi+wAAAcwAAAAaaGVhZGL+Q84AAACs" +
        "AAAANmhoZWEHCgOfAAAA5AAAACRobXR4BGUAAAAAAYgAAAAGbG9jYQANAAAAAAHEAAAABm1heHAABAAGAAABCAAAACBuYW1l" +
        "Dj8kzgAAAegAAADScG9zdAADAAAAAAK8AAAAIAABAAAAAQAA2dvxG18PPPUAAwPoAAAAAAAAAAAAAAAAAAAAAAB9AAADawLu" +
        "AAAAAwACAAAAAAAAAAEAAAMg/zgAAAPoAH0AfQNrAAEAAAAAAAAAAAAAAAAAAAABAAEAAAACAAQAAQAAAAAAAgAAAAAAAAAA" +
        "AAAAAAAAAAAAAwPoAZAABQAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAPz8/PwAA" +
        "AC4ALgMg/zgAAAMgAMgAAAAAAAAAAAAAAAAAAAAgAAAD6AAAAH0AAAAAAAIAAAADAAAAFAADAAEAAAAUAAQAIAAAAAQABAAB" +
        "AAAALv//AAAALv///9MAAQAAAAAAAAAAAA0AAAABAH0AAANrAu4AAwAAMxEhEX0C7gLu/RIAAAAAAAAGAE4AAwABBAkAAQAW" +
        "AAAAAwABBAkAAgAOABYAAwABBAkAAwAmACQAAwABBAkABAAmACQAAwABBAkABQAWAEoAAwABBAkABgAkAGAASwBhAG4AdgBh" +
        "AHMAIABUAGUAcwB0AFIAZQBnAHUAbABhAHIASwBhAG4AdgBhAHMAIABUAGUAcwB0ACAAUgBlAGcAdQBsAGEAcgBWAGUAcgBz" +
        "AGkAbwBuACAAMQAuADAASwBhAG4AdgBhAHMAVABlAHMAdAAtAFIAZQBnAHUAbABhAHIAAAADAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAAAAAAAAAAAA"
