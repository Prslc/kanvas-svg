package io.github.yukonga.kanvassvg

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Properties
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Pass -Pandroid.testInstrumentationRunnerArguments.svgBenchSamples=20; read the SvgBench logcat tag. */
class SvgRendererBenchmarkDeviceTest {
    @Test
    fun rendererBenchmark() {
        val count = InstrumentationRegistry.getArguments().getString("svgBenchSamples")
        assumeTrue("Pass svgBenchSamples to opt in", count != null)
        val n = requireNotNull(count).toInt()
        val fixtures = Properties()
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        assets.open("svg-benchmark.properties").reader().use { fixtures.load(it) }
        Log.i("SvgBench", "Android ${Build.MODEL} api=${Build.VERSION.SDK_INT} draw=RenderNode-record-only render=bitmap")
        AndroidBenchmark().run(fixtures, n)
    }

    private class AndroidBenchmark : SvgRendererBenchmark("art_process") {
        override fun log(message: String) { Log.i("SvgBench", message) }
        override fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: -1L
        override fun open(width: Int, height: Int): Target = RecordingTarget(width, height)

        override fun releaseImage(bitmap: ImageBitmap, verify: PixelCheck?) {
            val pixels = bitmap.asAndroidBitmap()
            try {
                verify?.invoke(pixels::getPixel)
            } finally {
                pixels.recycle()
            }
        }
    }

    private class RecordingTarget(private val width: Int, private val height: Int) : SvgRendererBenchmark.Target {
        private val available = Semaphore(0)
        private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT).apply {
            setOnImageAvailableListener({ available.release() }, Handler(Looper.getMainLooper()))
        }
        private val node = RenderNode("Benchmark").also { it.setPosition(0, 0, width, height) }
        private val renderer = HardwareRenderer().apply {
            isOpaque = false
            setSurface(reader.surface)
            setContentRoot(node)
        }

        override fun begin(): Canvas = Canvas(node.beginRecording(width, height))
        override fun end() = node.endRecording()

        override fun readPixels(verify: PixelCheck) {
            // A frame dropped in this vsync is rescheduled by HWUI. Wait for the actual image, not submission.
            val status = renderer.createRenderRequest().syncAndDraw()
            check(available.tryAcquire(5, TimeUnit.SECONDS)) { "No image after HWUI submission (status=$status)" }
            checkNotNull(reader.acquireNextImage()).use { image ->
                checkNotNull(image.hardwareBuffer).use { buffer ->
                    val hw = checkNotNull(Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB)))
                    try {
                        val pixels = checkNotNull(hw.copy(Bitmap.Config.ARGB_8888, false))
                        try {
                            verify(pixels::getPixel)
                        } finally {
                            pixels.recycle()
                        }
                    } finally {
                        hw.recycle()
                    }
                }
            }
        }

        override fun close() {
            renderer.destroy()
            reader.close()
        }
    }
}
