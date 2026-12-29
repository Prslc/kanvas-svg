package io.github.yukonga.kanvassvg

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import io.github.yukonga.kanvassvg.graphics.Bitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SvgDrawingParityTest {
    @Test
    fun nestedSvgIsolatesOnlyItsOwnBlendBackdrop() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="24" height="8">
              <style>.ink { mix-blend-mode: multiply }</style>
              <rect width="24" height="8" fill="red"/>
              <svg width="16" height="8">
                <rect width="8" height="8" fill="blue"/>
                <rect class="ink" width="16" height="8" fill="lime"/>
              </svg>
              <g><rect class="ink" x="16" width="8" height="8" fill="lime"/></g>
            </svg>
        """.trimIndent()).getOrThrow()
        repeat(2) {
            val pixels = doc.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.toPixelMap()
            assertEquals(0xff000000.toInt(), pixels[4, 4].toArgb())
            assertEquals(0xff00ff00.toInt(), pixels[12, 4].toArgb())
            assertEquals(0xff000000.toInt(), pixels[20, 4].toArgb())
        }
    }

    @Test
    fun externalUseBlendsWithItsSvgFragmentButNotTheOuterBackdrop() = svgRasterTest {
        val ink = SvgImageResource(SVG_MIME_TYPE, """
            <svg xmlns="http://www.w3.org/2000/svg">
              <rect id="ink" width="16" height="8" fill="lime" style="mix-blend-mode:multiply"/>
            </svg>
        """.trimIndent().encodeToByteArray())
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="24" height="8">
              <rect width="24" height="8" fill="red"/>
              <svg width="16" height="8">
                <rect width="8" height="8" fill="blue"/>
                <use href="tile.svg#ink"/>
              </svg>
              <use href="tile.svg#ink" x="16"/>
            </svg>
        """.trimIndent()).getOrThrow()
        val options = SvgRenderOptions { maxRasterScale = 1f; imageResolver = SvgImageResolver { ink } }
        val target = Bitmap.createBitmap(24, 8, Bitmap.Config.ARGB_8888)
        try {
            doc.drawResult(target.newCanvas().asComposeCanvas(), Size(24f, 8f), options).getOrThrow()
            for (pixels in listOf(target.asImageBitmap().toPixelMap(), doc.renderResult(options).getOrThrow().bitmap.toPixelMap())) {
                assertEquals(0xff000000.toInt(), pixels[4, 4].toArgb())
                assertEquals(0xff00ff00.toInt(), pixels[12, 4].toArgb())
                assertEquals(0xff000000.toInt(), pixels[20, 4].toArgb())
            }
        } finally {
            target.recycle()
        }
    }

    @Test
    fun nestedTransformBoxesRetainTightInstanceGeometryWithinTheWorkBudget() = svgRasterTest {
        // Fifteen quarter turns give one clockwise inverse about each instance's center.
        val group = """<g style="transform-box:fill-box;transform-origin:center;transform:matrix(0,1,-1,0,0,0)">"""
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="60">
              <defs><g id="source">
                ${group.repeat(15)}<rect x="10" y="20" width="1em" height="8" fill="red"/>${"</g>".repeat(15)}
              </g></defs>
              <g id="both"><use id="small" href="#source" font-size="16"/>
                <use id="large" href="#source" x="40" font-size="32"/>
              </g>
            </svg>
        """.trimIndent()).getOrThrow()
        assertEquals(SvgRect(14f, 8f, 56f, 32f), doc.measureElementBoundsResult("both").getOrThrow())
        assertEquals(SvgRect(62f, 8f, 8f, 32f), doc.measureElementBoundsResult("large").getOrThrow())
        assertEquals("large", doc.hitTestResult(66f, 10f).getOrThrow()?.elementId)
        assertNull(doc.hitTestResult(60f, 24f).getOrThrow())
        val pixels = doc.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.toPixelMap()
        assertEquals(0xffff0000.toInt(), pixels[18, 18].toArgb())
        assertEquals(0xffff0000.toInt(), pixels[66, 10].toArgb())
        assertEquals(0, pixels[60, 24].toArgb())
    }

    @Test
    fun rotatedInstancesUseTightGeometryForBoundingBoxClips() = svgRasterTest {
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
        val pixels = doc.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.toPixelMap()
        assertEquals(0xffff0000.toInt(), pixels[25, 50].toArgb())
        assertEquals(0, pixels[31, 50].toArgb())
    }

    @Test
    fun groupMeasurementComposesTransformsBeforeBoundingCurvesAndLines() = svgRasterTest {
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
    fun transparentTextStrokeStillSetsTheClipReferenceBox() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="30" height="40">
              <defs><font horiz-adv-x="1000">
                <font-face font-family="Cell" units-per-em="1000" ascent="800" descent="200"/>
                <glyph unicode="A" d="M0 0H400V800H0Z"/>
              </font></defs>
              <g font-family="Cell" font-size="10" stroke-opacity="0" stroke-width="4" stroke-linejoin="round">
                <text id="outline" x="10" y="14" stroke="red" clip-path="inset(0 0 0 25%) stroke-box">A</text>
                <text id="plain" x="10" y="30" stroke="none" clip-path="inset(0 0 0 25%) stroke-box">A</text>
              </g>
            </svg>
        """.trimIndent()).getOrThrow()
        assertEquals("outline", doc.hitTest(12f, 10f)?.elementId)
        assertNull(doc.hitTest(12f, 26f))
        assertEquals("plain", doc.hitTest(13f, 26f)?.elementId)
        val pixels = doc.renderResult(SvgRenderOptions { maxRasterScale = 2f }).getOrThrow().bitmap.toPixelMap()
        assertEquals(0xff000000.toInt(), pixels[24, 20].toArgb())
        assertEquals(0, pixels[24, 52].toArgb())
    }

    @Test
    fun staticRunsFollowTheChangingRootReferenceBox() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="80" height="20"
                 style="transform-box:fill-box;transform-origin:100% 0;transform:scale(.5,1)">
              <path d="M0 0H10V10H0Z" fill="red"/>
              <rect width="20" height="10" fill="blue"><animate attributeName="width" from="20" to="60" dur="1s"/></rect>
            </svg>
        """.trimIndent()).getOrThrow()
        for (time in listOf(250L, 750L, 250L)) {
            for (policy in listOf(SvgDisplayListCachePolicy.Auto, SvgDisplayListCachePolicy.Disabled)) {
                val target = Bitmap.createBitmap(80, 20, Bitmap.Config.ARGB_8888)
                try {
                    doc.drawResult(target.newCanvas().asComposeCanvas(), Size(80f, 20f), SvgRenderOptions {
                        sampleTimeMillis = time
                        displayListCachePolicy = policy
                    }).getOrThrow()
                    val pixels = target.asImageBitmap().toPixelMap()
                    val blue = 0xff0000ff.toInt()
                    assertEquals(if (time == 250L) blue else 0, pixels[17, 5].toArgb(), "$policy at $time ms")
                    assertEquals(blue, pixels[27, 5].toArgb())
                    assertEquals(if (time == 250L) 0 else blue, pixels[45, 5].toArgb())
                } finally {
                    target.recycle()
                }
            }
        }
        doc.clearCache()
    }

    @Test
    fun imageBlendingStartsWithAnIsolatedBackdropInEveryColorSpace() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="16" height="8">
              <rect width="16" height="8" fill="red"/>
              <image x="4" width="8" height="8" href="tile.svg"/>
            </svg>
        """.trimIndent()).getOrThrow()
        for (space in listOf("", "color-interpolation='sRGB'", "color-interpolation='linearRGB'")) {
            val tile = SvgImageResource(SVG_MIME_TYPE, """
                <svg xmlns="http://www.w3.org/2000/svg" width="8" height="8" $space>
                  <rect width="4" height="8" fill="lime" style="mix-blend-mode:multiply"/>
                </svg>
            """.trimIndent().encodeToByteArray())
            val options = SvgRenderOptions { maxRasterScale = 1f; imageResolver = SvgImageResolver { tile } }
            val target = Bitmap.createBitmap(16, 8, Bitmap.Config.ARGB_8888)
            try {
                doc.drawResult(target.newCanvas().asComposeCanvas(), Size(16f, 8f), options).getOrThrow()
                for (pixels in listOf(target.asImageBitmap().toPixelMap(), doc.renderResult(options).getOrThrow().bitmap.toPixelMap())) {
                    assertEquals(0xff00ff00.toInt(), pixels[6, 4].toArgb(), space)
                    assertEquals(0xffff0000.toInt(), pixels[10, 4].toArgb(), space)
                }
            } finally {
                target.recycle()
            }
        }
    }

    private fun draw(document: ParsedSvgDocument, options: SvgRenderOptions, check: (Int, Int) -> Int) {
        val target = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        try {
            val links = document.drawResult(target.newCanvas().asComposeCanvas(), Size(80f, 40f), options).getOrThrow()
            val pixels = target.asImageBitmap().toPixelMap()
            for (x in 4..76 step 8) {
                assertEquals(check(x, 20), pixels[x, 20].toArgb(), "x=$x, t=${options.sampleTimeMillis}, ${options.displayListCachePolicy}")
            }
            if (document.hasElement("anchor")) {
                assertEquals("#target", SvgLinkRegion.hitTest(links, 72f, 20f)?.href)
                assertNull(SvgLinkRegion.hitTest(links, 60f, 20f))
            }
        } finally {
            target.recycle()
        }
    }

    @Test
    fun directLinearCompositingRetainsBackdropAndDeviceLinkCoordinates() = svgRasterTest {
        val document = parseSvgDocumentResult("""
            <svg width="40" height="20">
              <rect width="40" height="20" fill="black"/>
              <g color-interpolation="linearRGB">
                <rect width="16" height="20" fill="white" fill-opacity=".5"/>
                <g opacity=".5" transform="translate(16 0)">
                  <rect width="12" height="20" fill="white"/><rect x="4" width="12" height="20" fill="white"/>
                </g>
              </g>
              <a id="anchor" href="#target"><rect x="32" width="8" height="20" fill="white" fill-opacity=".5"/></a>
            </svg>
        """.trimIndent()).getOrThrow()
        for (policy in listOf(SvgDisplayListCachePolicy.Disabled, SvgDisplayListCachePolicy.Auto, SvgDisplayListCachePolicy.Auto)) {
            draw(document, SvgRenderOptions { displayListCachePolicy = policy }) { x, _ ->
                if (x < 64) 0xffbcbcbc.toInt() else 0xff808080.toInt()
            }
        }
        document.clearCache()
    }

    @Test
    fun identityBlurKeepsTheLocalBackdropForLinearChildren() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg width="80" height="40">
              <filter id="zero"><feGaussianBlur stdDeviation="0"/></filter>
              <g filter="url(#zero)">
                <rect width="80" height="40" fill="red"/>
                <rect width="80" height="40" fill="red" fill-opacity=".5" color-interpolation="linearRGB"/>
              </g>
            </svg>
        """.trimIndent()).getOrThrow()
        for (policy in listOf(SvgDisplayListCachePolicy.Disabled, SvgDisplayListCachePolicy.Auto, SvgDisplayListCachePolicy.Auto)) {
            draw(doc, SvgRenderOptions { displayListCachePolicy = policy }) { _, _ -> 0xffff0000.toInt() }
        }
        assertEquals(0xffff0000.toInt(), doc.renderResult().getOrThrow().bitmap.toPixelMap()[40, 20].toArgb())
        doc.clearCache()
    }

    @Test
    fun animatedColorSpaceCompositesBeforeGroupOpacity() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg width="80" height="40" color-interpolation="sRGB">
              <g opacity=".5">
                <rect width="80" height="40" fill="black"/>
                <rect width="80" height="40" fill="white" fill-opacity=".5">
                  <set attributeName="color-interpolation" to="linearRGB" begin=".1s" dur="1s"/>
                </rect>
              </g>
            </svg>
        """.trimIndent()).getOrThrow()
        for (time in listOf(0L, 200L, 1200L)) {
            val options = SvgRenderOptions { maxRasterScale = 1f; sampleTimeMillis = time }
            // A premultiplied component of 94 at alpha 128 unpremultiplies to 187.
            val expected = if (time == 200L) 0x80bbbbbb.toInt() else 0x80808080.toInt()
            assertEquals(expected, doc.renderResult(options).getOrThrow().bitmap.toPixelMap()[40, 20].toArgb(), "t=$time")
            draw(doc, options) { _, _ -> expected }
        }
        doc.clearCache()
    }

    @Test
    fun rootBitmapSamplingTracksHostScaleAcrossRecordAndReplay() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg width="1" height="1" color-interpolation="linearRGB">
              <rect width="1" height="1" fill="black"/>
              <rect width=".5" height="1" fill="white"/>
            </svg>
        """.trimIndent()).getOrThrow()
        for (policy in listOf(SvgDisplayListCachePolicy.Disabled, SvgDisplayListCachePolicy.Auto)) {
            for (scale in listOf(1, 64, 64)) {
                val target = Bitmap.createBitmap(scale, scale, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = target.newCanvas().asComposeCanvas()
                    canvas.scale(scale.toFloat(), scale.toFloat())
                    doc.drawResult(canvas, Size(1f, 1f), SvgRenderOptions { displayListCachePolicy = policy }).getOrThrow()
                    val pixels = target.asImageBitmap().toPixelMap()
                    if (scale == 1) assertEquals(255, pixels[0, 0].toArgb() ushr 24)
                    else {
                        assertEquals(-1, pixels[8, 32].toArgb(), policy.toString())
                        assertEquals(0xff000000.toInt(), pixels[56, 32].toArgb(), policy.toString())
                    }
                } finally {
                    target.recycle()
                }
            }
        }
        assertTrue(doc.displayListCacheHits > 0)
        doc.clearCache()
    }

    @Test
    fun toAnimationResolvesTheBaseAgainstTheActualMediaViewport() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg width="80" height="40">
              <style>@media (min-width: 70px) { rect { fill: blue } }</style>
              <rect width="80" height="40" fill="red"><animate attributeName="fill" to="white" dur="2s"/></rect>
            </svg>
        """.trimIndent()).getOrThrow()
        for (viewport in listOf(null, SvgSize(60, 40), null)) {
            val sample = SvgRenderOptions { this.viewport = viewport; sampleTimeMillis = 1000L; maxRasterScale = 1f }
            val pixels = doc.renderResult(sample).getOrThrow().bitmap.toPixelMap()
            assertEquals(if (viewport == null) 0xff8080ff.toInt() else 0xffff8080.toInt(), pixels[10, 10].toArgb())
        }
    }

    @Test
    fun animatedMotionReferenceChangesTheTransformOfStaticChildren() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg width="80" height="40" style="offset-path:url(#track);offset-distance:0%;offset-rotate:0deg;transform-origin:0 0">
              <defs><line id="track" x1="0" x2="80">
                <set attributeName="x1" attributeType="XML" to="40" begin=".5s" dur="1s"/>
              </line></defs>
              <path d="M0 0H10V40H0Z" fill="red"/>
            </svg>
        """.trimIndent()).getOrThrow()
        for (time in listOf(250L, 750L, 1500L)) {
            for (policy in listOf(SvgDisplayListCachePolicy.Auto, SvgDisplayListCachePolicy.Disabled)) {
                val options = SvgRenderOptions { sampleTimeMillis = time; displayListCachePolicy = policy }
                draw(doc, options) { x, _ -> if (x == (if (time == 750L) 44 else 4)) 0xffff0000.toInt() else 0 }
            }
        }
        doc.clearCache()
    }

    @Test
    fun repeatedPaintsKeepTheSameEdgeCoverageInStaticRunsAndStackingOrder() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg width="80" height="40">
              <rect x=".5" y=".5" width="10" height="10" fill="red"/>
              <rect x=".5" y=".5" width="10" height="10" fill="red"/>
              <circle cy="20" r="2"><animate attributeName="cx" values="30;60" dur="1s"/></circle>
            </svg>
        """.trimIndent()).getOrThrow()
        fun edge(policy: SvgDisplayListCachePolicy, css: String? = null): IntArray {
            val target = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
            try {
                val options = SvgRenderOptions { displayListCachePolicy = policy; additionalCss = css; sampleTimeMillis = 250L }
                doc.drawResult(target.newCanvas().asComposeCanvas(), Size(80f, 40f), options).getOrThrow()
                val pixels = target.asImageBitmap().toPixelMap()
                return IntArray(11) { pixels[it, 0].toArgb() }
            } finally {
                target.recycle()
            }
        }
        val ordered = edge(SvgDisplayListCachePolicy.Disabled, "circle { z-index: 0 }")
        assertTrue(ordered.contentEquals(edge(SvgDisplayListCachePolicy.Disabled)))
        repeat(2) { assertTrue(ordered.contentEquals(edge(SvgDisplayListCachePolicy.Auto))) }
        doc.clearCache()
    }

    @Test
    fun intermediateOffsetsUseTheActualFilterGridAndHardClip() = svgRasterTest {
        for (left in listOf("0", ".25", ".75")) {
            val doc = parseSvgDocumentResult("""
                <svg width="128" height="96">
                  <filter id="f" filterUnits="userSpaceOnUse" x="$left" y="0" width="96" height="96">
                    <feOffset dx="64"/><feOffset dx="-64"/>
                  </filter>
                  <rect x="30" width="3" height="96" fill="red" filter="url(#f)"/>
                </svg>
            """.trimIndent()).getOrThrow()
            for (software in listOf(true, false)) {
                val options = SvgRenderOptions { maxRasterScale = 1f; softwareFiltering = software }
                val pixels = doc.renderResult(options).getOrThrow().bitmap.toPixelMap()
                assertEquals(0xffff0000.toInt(), pixels[31, 48].toArgb())
                assertEquals(if (left == ".75") 0xffff0000.toInt() else 0, pixels[32, 48].toArgb(), "x=$left, software=$software")
            }
        }
    }

    @Test
    fun zeroDimensionIgnoresOnlyObjectBoxClips() = svgRasterTest {
        val document = parseSvgDocumentResult("""
            <svg width="100" height="100" stroke="red" stroke-width="6">
              <clipPath id="unit" clipPathUnits="objectBoundingBox"><rect width="1" height="1"/></clipPath>
              <clipPath id="left"><rect width="30" height="100"/></clipPath>
              <clipPath id="empty" clipPathUnits="objectBoundingBox"/>
              <line id="h" x1="10" y1="20" x2="90" y2="20" clip-path="url(#unit)"/>
              <line id="v" x1="90" y1="30" x2="90" y2="90" clip-path="url(#unit)"/>
              <line id="u" x1="10" y1="60" x2="70" y2="60" clip-path="url(#left)"/>
              <rect x="10" y="80" width="40" height="15" clip-path="url(#empty)"/>
            </svg>
        """.trimIndent()).getOrThrow()
        val pixels = document.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow().bitmap.toPixelMap()
        fun check(x: Int, y: Int, id: String?) {
            assertEquals(id, document.hitTest(x.toFloat(), y.toFloat())?.elementId)
            assertEquals(if (id == null) 0 else 0xffff0000.toInt(), pixels[x, y].toArgb())
        }
        check(50, 21, "h")
        check(91, 60, "v")
        check(15, 60, "u")
        check(50, 60, null)
        check(30, 87, null)
    }

    @Test
    fun inheritedFilterResolutionControlsDirectDrawingAndReplay() = svgRasterTest {
        val document = parseSvgDocumentResult("""
            <svg width="80" height="40">
              <defs>
                <filter id="base" x="0" y="0" width="100%" height="100%" filterRes="0">
                  <feFlood flood-color="red"/>
                </filter>
                <filter id="inherited" href="#base"/>
                <filter id="override" href="#base" filterRes="1 2"/>
              </defs>
              <rect width="40" height="40" filter="url(#inherited)"/>
              <rect x="40" width="40" height="40" filter="url(#override)"/>
            </svg>
        """.trimIndent()).getOrThrow()
        for (policy in listOf(SvgDisplayListCachePolicy.Disabled, SvgDisplayListCachePolicy.Auto, SvgDisplayListCachePolicy.Auto)) {
            draw(document, SvgRenderOptions { displayListCachePolicy = policy }) { x, _ -> if (x < 40) 0 else 0xffff0000.toInt() }
        }
        document.clearCache()
    }

    @Test
    fun wholeDocumentReplayNeverSubstitutesAnAnimatedFramesStaticRun() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="80" height="40">
              <path d="M0 0H40V40H0Z" fill="red"/>
              <rect x="40" width="40" height="40" fill="blue">
                <set attributeName="fill" to="lime" begin=".25s" dur="1s"/>
              </rect>
            </svg>
        """.trimIndent()).getOrThrow()
        try {
            // The time-independent path is stored with time-zero options before the first full draw.
            for (time in listOf(500L, 750L, 0L, 0L)) {
                draw(doc, SvgRenderOptions { sampleTimeMillis = time }) { x, _ ->
                    when {
                        x < 40 -> 0xffff0000.toInt()
                        time == 0L -> 0xff0000ff.toInt()
                        else -> 0xff00ff00.toInt()
                    }
                }
            }
        } finally {
            doc.clearCache()
        }
    }

    @Test
    fun replayKeepsViewportDpiAndExactTargetSizeSeparateUnderAHostClip() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="100%" height="100%">
              <a href="#ink"><rect width=".25in" height="100%" fill="red"/></a>
            </svg>
        """.trimIndent()).getOrThrow()
        fun drawTile(size: Size, viewportWidth: Int, dpi: Float, inkWidth: Float) {
            val target = Bitmap.createBitmap(72, 24, Bitmap.Config.ARGB_8888)
            try {
                val canvas = target.newCanvas()
                canvas.translate(4f, 4f)
                canvas.clipRect(4f, 0f, 64f, 16f, antiAlias = false)
                val options = SvgRenderOptions { viewport = SvgSize(viewportWidth, 16); renderDpi = dpi }
                val links = doc.drawResult(canvas.asComposeCanvas(), size, options).getOrThrow()
                assertEquals(SvgRect(0f, 0f, inkWidth, size.height), links.single().bounds)
                val pixels = target.asImageBitmap().toPixelMap()
                assertEquals(0, pixels[6, 8].toArgb())
                assertEquals(0xffff0000.toInt(), pixels[12, 8].toArgb())
                assertEquals(0, pixels[inkWidth.toInt() + 6, 8].toArgb())
            } finally {
                target.recycle()
            }
        }
        try {
            val size = Size(64f, 16f)
            drawTile(size, 64, 96f, 24f)
            drawTile(size, 64, 48f, 12f)
            drawTile(size, 128, 96f, 12f)
            drawTile(size, 64, 96f, 24f)
            assertTrue(doc.displayListCacheHits > 0)
            drawTile(Size(64.5f, 16f), 64, 96f, 24.1875f)
            drawTile(Size(64f, 8f), 64, 96f, 24f)
        } finally {
            doc.clearCache()
        }
    }

    @Test
    fun animatedRunKeepsTheHostClipFractionalTargetAndLiveLinkCoordinates() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg xmlns="http://www.w3.org/2000/svg" width="16" height="8">
              <path d="M0 0H24V8H0Z" fill="blue"/>
              <a href="#moving"><rect x="4" width="2" height="8" fill="red">
                <set attributeName="x" to="8" begin=".5s" dur="1s"/>
              </rect></a>
            </svg>
        """.trimIndent()).getOrThrow()
        try {
            for (width in listOf(16f, 16.25f)) for (time in listOf(250L, 750L)) {
                val target = Bitmap.createBitmap(84, 8, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = target.newCanvas()
                    canvas.translate(4f, 0f)
                    canvas.scale(4f, 1f)
                    canvas.clipRect(1f, 0f, 20f, 8f, antiAlias = false)
                    val options = SvgRenderOptions { sampleTimeMillis = time }
                    val links = doc.drawResult(canvas.asComposeCanvas(), Size(width, 8f), options).getOrThrow()
                    val x = if (time == 250L) 4f else 8f
                    assertEquals(SvgRect(x * width / 16f, 0f, width / 8f, 8f), links.single().bounds)
                    val pixels = target.asImageBitmap().toPixelMap()
                    val right = 4 + (4 * width).toInt()
                    assertEquals(0, pixels[7, 4].toArgb())
                    assertEquals(0xffff0000.toInt(), pixels[8 + 4 * x.toInt(), 4].toArgb())
                    assertEquals(0xff0000ff.toInt(), pixels[right - 1, 4].toArgb())
                    assertEquals(0, pixels[right, 4].toArgb())
                } finally {
                    target.recycle()
                }
            }
        } finally {
            doc.clearCache()
        }
    }

    @Test
    fun staticRunsRespectTimeViewportCssAndSiblingOrder() = svgRasterTest {
        val document = parseSvgDocumentResult("""
            <svg width="40" height="20" viewBox="10 0 40 20">
              <g fill="var(--ink,blue)"><path d="M10 0h20v20H10z"/><rect x="30" width="20" height="20"/></g>
              <rect id="moving" x="10" width="8" height="20" fill="red"/>
              <animate href="#moving" attributeName="x" from="10" to="42" dur="1s" fill="freeze"/>
              <g><rect x="46" width="4" height="20" fill="lime"/></g>
            </svg>
        """.trimIndent()).getOrThrow()
        for (time in listOf(250L, 750L, 500L, 1000L, 250L)) {
            val options = SvgRenderOptions {
                sampleTimeMillis = time
                if (time == 500L) cssVariables = mapOf("--ink" to "#ff00ff")
            }
            draw(document, options) { x, _ ->
                val left = (64 * time / 1000).toInt()
                when {
                    x >= 72 -> 0xff00ff00.toInt()
                    x in left until left + 16 -> 0xffff0000.toInt()
                    time == 500L -> 0xffff00ff.toInt()
                    else -> 0xff0000ff.toInt()
                }
            }
            if (time == 1000L) document.clearCache()
        }
        assertTrue(document.displayListCacheHits > 0, "An unchanged background should replay between distinct samples")
        document.clearCache()
    }

    @Test
    fun animatedAncestorsAndPaintServersCannotFreezeInStaticRuns() = svgRasterTest {
        val document = parseSvgDocumentResult("""
            <svg width="80" height="40">
              <style>@keyframes ink { from {fill:red} to {fill:blue} } .live {animation:ink 1s steps(2,end) forwards}</style>
              <linearGradient id="grad"><stop stop-color="red"><set attributeName="stop-color" to="blue" begin=".5s" fill="freeze"/></stop></linearGradient>
              <g class="live"><path d="M0 0H40V40H0Z"/></g>
              <g><path d="M40 0H80V40H40Z" fill="url(#grad)"/></g>
            </svg>
        """.trimIndent()).getOrThrow()
        for (ms in listOf(100L, 1000L, 200L)) {
            draw(document, SvgRenderOptions { sampleTimeMillis = ms }) { _, _ ->
                if (ms == 1000L) 0xff0000ff.toInt() else 0xffff0000.toInt()
            }
        }
        document.clearCache()
    }

    @Test
    fun ancestorObjectBoxAndBasicClipsApplyBeforeRetargetingButMasksDoNot() = svgRasterTest {
        val document = parseSvgDocumentResult("""
            <svg width="100" height="50">
              <defs>
                <path id="tile" d="M0 0H60V40H0Z"/>
                <clipPath id="left" clipPathUnits="objectBoundingBox"><rect width=".5" height="1"/></clipPath>
                <mask id="black"><rect width="100" height="50" fill="black"/></mask>
              </defs>
              <rect id="back" width="100" height="50"/>
              <g transform="translate(10 5)" clip-path="url(#left)">
                <use id="front" href="#tile" clip-path="inset(0 0 0 10px) fill-box" mask="url(#black)"/>
              </g>
            </svg>
        """.trimIndent()).getOrThrow()
        assertEquals("front", document.hitTest(25f, 15f)?.elementId)
        assertEquals("back", document.hitTest(15f, 15f)?.elementId)
        assertEquals("back", document.hitTest(55f, 15f)?.elementId)
        assertEquals("back", document.hitTest(25f, 47f)?.elementId)
    }

    @Test
    fun nestedTextLinksExposeOnlyTheirOwnGlyphCells() = svgRasterTest {
        val doc = parseSvgDocumentResult("""
            <svg width="80" height="40">
              <defs><font horiz-adv-x="1000">
                <font-face font-family="Cell" units-per-em="1000" ascent="800" descent="200"/>
                <glyph unicode="A" d="M0 0H400V800H0Z"/>
              </font></defs>
              <text font-family="Cell" font-size="10" y="20" transform="translate(5 0)"><a href="#first"><tspan x="0">A</tspan></a><a href="#second" id="link"><tspan x="40" id="span">A</tspan></a></text>
            </svg>
        """.trimIndent()).getOrThrow()
        val rendered = doc.renderResult(SvgRenderOptions { maxRasterScale = 1f }).getOrThrow()
        assertEquals("#first", rendered.hitTest(12f, 16f)?.href)
        assertNull(rendered.hitTest(30f, 16f))
        val second = rendered.hitTest(52f, 16f)
        assertEquals("#second", second?.href)
        assertEquals(SvgRect(45f, 12f, 10f, 10f), second?.bounds)
        assertEquals(second?.bounds, doc.measureElementBounds("link"))
        assertEquals(second?.bounds, doc.measureElementBounds("span"))
    }

    @Test
    fun transformedStrokeHitsRespectVectorEffectAndInvisiblePaint() = svgRasterTest {
        val document = parseSvgDocumentResult("""
            <svg width="100" height="80">
              <g transform="scale(3)" fill="none" stroke="black" stroke-width="4" stroke-opacity="0">
                <path id="scaled" d="M1 5H30"/>
                <path id="host" d="M1 15H30" vector-effect="non-scaling-stroke"/>
              </g>
              <path id="unpainted" d="M1 70H90" stroke="none" stroke-width="8" pointer-events="stroke"/>
            </svg>
        """.trimIndent()).getOrThrow()
        assertEquals("scaled", document.hitTest(10f, 20f)?.elementId)
        assertEquals("host", document.hitTest(10f, 46f)?.elementId)
        assertNull(document.hitTest(10f, 50f))
        assertEquals("unpainted", document.hitTest(25f, 72f)?.elementId)
    }
}
