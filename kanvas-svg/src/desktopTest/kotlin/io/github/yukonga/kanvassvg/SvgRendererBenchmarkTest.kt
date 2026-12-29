package io.github.yukonga.kanvassvg

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.asSkiaBitmap
import com.sun.management.ThreadMXBean
import io.github.yukonga.kanvassvg.graphics.Bitmap
import java.io.File
import java.lang.management.ManagementFactory
import java.util.Properties
import kotlin.test.Test
import org.junit.Assume.assumeTrue

/** Set SVG_BENCH_SAMPLES=20 and rerun this test. Results go to the desktop test XML (system-out). */
class SvgRendererBenchmarkTest {
    @Test
    fun rendererBenchmark() {
        val count = System.getenv("SVG_BENCH_SAMPLES")
        assumeTrue("Set SVG_BENCH_SAMPLES to opt in", count != null)
        val fixtures = Properties()
        File("src/androidDeviceTest/assets/svg-benchmark.properties").reader().use { fixtures.load(it) }
        println("SvgBench desktop jvm=${System.getProperty("java.version")} draw=Skia-raster render=bitmap")
        DesktopBenchmark().run(fixtures, requireNotNull(count).toInt())
    }

    private class DesktopBenchmark : SvgRendererBenchmark("jvm_thread") {
        private val bean = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)
            ?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }

        override fun allocated(): Long = bean?.currentThreadAllocatedBytes ?: -1L
        override fun log(message: String) = println("SvgBench $message")

        override fun releaseImage(bitmap: ImageBitmap, verify: PixelCheck?) {
            val pixels = bitmap.asSkiaBitmap()
            try {
                verify?.invoke(pixels::getColor)
            } finally {
                pixels.close()
            }
        }

        override fun open(width: Int, height: Int): Target = object : Target {
            private val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            private val raster = target.newCanvas()
            private val canvas = raster.asComposeCanvas()
            override fun begin() = canvas.also { raster.clear(0) }
            override fun end() = Unit // The raster canvas draws immediately.
            override fun readPixels(verify: PixelCheck) = verify(target.native::getColor)
            override fun close() = target.recycle()
        }
    }
}
