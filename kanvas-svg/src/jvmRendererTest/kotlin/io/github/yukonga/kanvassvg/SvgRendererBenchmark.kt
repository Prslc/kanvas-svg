package io.github.yukonga.kanvassvg

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import java.util.Properties

internal typealias PixelCheck = ((Int, Int) -> Int) -> Unit

/** Both JVM targets measure the same calls. Canvas setup, device submission and readback are outside the interval. */
internal abstract class SvgRendererBenchmark(private val allocationScope: String) {
    abstract fun allocated(): Long
    abstract fun log(message: String)
    abstract fun open(width: Int, height: Int): Target
    abstract fun releaseImage(bitmap: ImageBitmap, verify: PixelCheck?)

    interface Target : AutoCloseable {
        fun begin(): Canvas
        fun end()
        fun readPixels(verify: PixelCheck)
    }

    fun run(fixtures: Properties, n: Int) {
        require(n in 2..40)
        val paths = grid(fixtures, "path", 800, 40, 10, 10)
        val uses = grid(fixtures, "use", 250, 25, 16, 20)
        val texts = grid(fixtures, "text", 40, 4, 100, 24, baseline = 18)
        for (scene in Scene.entries) {
            val width = if (scene == Scene.mask1024) 1024 else 400
            val height = if (scene == Scene.mask1024) 1024 else 240
            val body = fixtures.getProperty(scene.name).replace("@paths", paths).replace("@uses", uses).replace("@texts", texts)
            val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height">$body</svg>"""
            if (scene == Scene.paths800) pointerSweep(svg, n)
            val size = Size(width.toFloat(), height.toFloat())
            val live = scene == Scene.animated || scene == Scene.morph
            val modes = if (scene.ordinal % 2 == 0) Mode.entries else Mode.entries.asReversed()
            open(width, height).use { target ->
                for (mode in modes) {
                    if (mode == Mode.drawPausedAuto && !live) continue
                    // A fresh parsed document per mode; the first call is not a process cold start.
                    val document = parseSvgDocumentResult(svg).getOrThrow()
                    val samples = Samples(n)
                    try {
                        for (i in 0..n) {
                            val ms = if (live && mode != Mode.drawPausedAuto) 500L * i / n else 0L
                            val options = SvgRenderOptions {
                                maxRasterScale = 1f
                                sampleTimeMillis = ms
                                softwareFiltering = mode == Mode.renderSoftware
                                if (mode == Mode.drawDisabled) displayListCachePolicy = SvgDisplayListCachePolicy.Disabled
                            }
                            val verify = i == 0 || i == n
                            val links = when (mode) {
                                Mode.renderDefault, Mode.renderSoftware -> {
                                    val image = samples.time(i) { document.renderResult(options) }.getOrThrow()
                                    releaseImage(image.bitmap, if (verify) { pixels -> verifyPixels(scene, ms, pixels) } else null)
                                    image.linkRegions
                                }
                                Mode.drawDisabled, Mode.drawAuto, Mode.drawPausedAuto -> {
                                    val canvas = target.begin()
                                    val result = try {
                                        samples.time(i) { document.drawResult(canvas, size, options) }.getOrThrow()
                                    } finally {
                                        target.end()
                                    }
                                    if (verify) target.readPixels { pixels -> verifyPixels(scene, ms, pixels) }
                                    result
                                }
                            }
                            when (scene) {
                                Scene.paths800 -> check(SvgLinkRegion.hitTest(links, 393f, 193f)?.href == "#grid")
                                Scene.use250 -> check(SvgLinkRegion.hitTest(links, 390f, 186f)?.href == "#tile")
                                Scene.animated, Scene.morph -> {
                                    val x = ms * 0.32f + 12f
                                    check(SvgLinkRegion.hitTest(links, x, 220f)?.href == "#moving") { "$scene $mode $ms ms: $links" }
                                }
                                else -> Unit
                            }
                        }
                        if (scene == Scene.animated && mode == Mode.drawAuto) {
                            check(document.displayListCacheHits > 0) { "Static background was redrawn on every frame" }
                        }
                        samples.report("$scene $mode", document.displayListCacheHits)
                    } finally {
                        document.clearCache()
                    }
                }
            }
        }
    }

    private enum class Scene { paths800, use250, text40, animated, morph, shadow, morphology, mask1024 }
    private enum class Mode { renderDefault, renderSoftware, drawDisabled, drawAuto, drawPausedAuto }

    private fun grid(fixtures: Properties, key: String, count: Int, columns: Int, dx: Int, dy: Int, baseline: Int = 0): String {
        val template = fixtures.getProperty(key)
        return buildString {
            repeat(count) { i ->
                append(template.replace("@i", i.toString()).replace("@x", (i % columns * dx).toString())
                    .replace("@y", (i / columns * dy + baseline).toString()))
            }
        }
    }

    private fun pointerSweep(svg: String, n: Int) {
        val document = parseSvgDocumentResult(svg).getOrThrow()
        val samples = Samples(2 * n - 1)
        // Alternate path interiors and gaps along the last row. One call per sample.
        for (i in 0 until 2 * n) {
            val x = 3f + i * 5f
            val hit = samples.time(i) { document.hitTestResult(x, 193f) }.getOrThrow()
            if (i % 2 == 0) {
                check(hit?.elementId == "p${760 + i / 2}" && hit.href == "#grid") { "x=$x: $hit" }
            } else {
                check(hit == null) { "x=$x: $hit" }
            }
        }
        samples.report("paths800 hitTest", 0)
        document.clearCache()
    }

    private fun verifyPixels(scene: Scene, ms: Long, argb: (Int, Int) -> Int) {
        fun alpha(x: Int) = argb(x, 112) ushr 24
        val blue = 0xff0000ff.toInt()
        when (scene) {
            Scene.paths800 -> check(argb(3, 3) == blue && argb(393, 193) == blue && argb(398, 193) == 0) {
                "Path grid: "+listOf(argb(3, 3), argb(393, 193), argb(398, 193)).joinToString { it.toUInt().toString(16) }
            }
            Scene.use250 -> check(argb(6, 6) == blue && argb(390, 186) == blue && argb(398, 186) == 0)
            Scene.text40 -> {
                // Check visible ink, not platform-dependent glyph metrics or fallback outlines.
                for (row in 0..9) {
                    check((row * 24 until row * 24 + 20).any { y -> (0..90).any { x -> argb(x, y) ushr 24 > 0 } })
                }
            }
            Scene.animated, Scene.morph -> {
                if (scene == Scene.animated) check(argb(393, 193) == blue)
                val x = (ms * 320 / 1000).toInt()
                check(argb(x + 12, 220) == 0xffff0000.toInt() && argb(if (x == 0) 172 else 12, 220) == 0)
            }
            Scene.shadow -> {
                // The offset edge is at x=192. Sample the falloff at -sigma, zero and +sigma.
                check(argb(96, 112) == blue && alpha(184) > alpha(192) && alpha(192) > alpha(200) && alpha(200) > 0)
            }
            Scene.morphology -> {
                // Dilation beside opaque black takes max premultiplied red: linear 0.5 encodes to 188,
                // sRGB 0.5 to 128. Allow one 8-bit step for quantization of the source alpha.
                for (y in intArrayOf(64, 176)) {
                    val color = argb(96, y)
                    val expected = if (y == 64) 188 else 128
                    check(color and 0xff00ffff.toInt() == 0xff000000.toInt() && (color ushr 16 and 255) in expected - 1..expected + 1) {
                        "Morphology at y=$y: ${color.toUInt().toString(16)}"
                    }
                }
            }
            Scene.mask1024 -> check(argb(256, 512) == blue && argb(768, 512) == 0)
        }
    }

    private inner class Samples(private val n: Int) {
        private val ns = LongArray(n + 1)
        private val bytes = LongArray(n + 1)

        inline fun <T> time(index: Int, call: () -> T): T {
            val before = allocated()
            val start = System.nanoTime()
            val result = call()
            ns[index] = System.nanoTime() - start
            val after = allocated()
            bytes[index] = if (before >= 0 && after >= before) after - before else -1L
            return result
        }

        fun report(label: String, replays: Int) {
            // Keep the first observation separate. Median of the remaining n, nearest-rank p95.
            ns.sort(1, ns.size)
            bytes.sort(1, bytes.size)
            fun median(a: LongArray) = (a[(n + 1) / 2] + a[n / 2 + 1]) / 2
            val allocation = if (bytes[0] < 0 || bytes[1] < 0) "unavailable" else "${bytes[0]}/${median(bytes)}"
            log("$label first_ns=${ns[0]} repeat_n=$n p50_ns=${median(ns)} p95_ns=${ns[(95 * n + 99) / 100]} " +
                "${allocationScope}_bytes_first/p50=$allocation displayListHits=$replays")
        }
    }
}
