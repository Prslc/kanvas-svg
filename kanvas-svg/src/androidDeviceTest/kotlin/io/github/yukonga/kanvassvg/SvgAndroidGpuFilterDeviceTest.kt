package io.github.yukonga.kanvassvg

import android.graphics.Bitmap as AndroidBitmap
import android.graphics.Color
import android.graphics.ColorSpace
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
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SvgAndroidGpuFilterDeviceTest {
    @Test
    fun allAgslShadersCompileAndTwoTierGpuFiltersMatchSoftwareReference() {
        val shaderErrors = verifyAllAgslShadersCompile()
        assertEquals("All 14 AGSL shaders must compile cleanly: $shaderErrors", emptyList<String>(), shaderErrors)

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

            // clearCache() must discard the cached RenderNode so the next draw re-records and executes Tier 2 again.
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

private const val ANDROID_SQUARE_PERIOD_FONT =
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
