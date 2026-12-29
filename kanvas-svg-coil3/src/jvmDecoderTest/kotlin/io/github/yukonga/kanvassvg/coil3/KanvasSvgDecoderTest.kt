package io.github.yukonga.kanvassvg.coil3

import androidx.compose.ui.graphics.Color
import coil3.BitmapImage
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.request.maxBitmapSize
import coil3.size.Dimension
import coil3.size.Scale
import coil3.size.Size
import coil3.toBitmap
import io.github.yukonga.kanvassvg.SvgException
import io.github.yukonga.kanvassvg.SvgFailureReason
import io.github.yukonga.kanvassvg.SvgParseOptions
import kotlinx.coroutines.test.runTest
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KanvasSvgDecoderTest {
    private val svg = """<svg width="40" height="20"><rect width="20" height="20" fill="currentColor"/></svg>"""
    private val factory = KanvasSvgDecoder.Factory()
    private val loader = ImageLoader.Builder(context).components { add(factory) }.build()

    @AfterTest
    fun close() = loader.shutdown()

    private suspend fun decode(
        bytes: ByteArray = svg.encodeToByteArray(),
        decoder: KanvasSvgDecoder.Factory = factory,
        options: Options = Options(context),
        mime: String? = null,
    ) = ImageSource(Buffer().write(bytes), options.fileSystem).use { source ->
        val result = SourceFetchResult(source, mime, DataSource.MEMORY)
        val decoded = decoder.create(result, options, loader)?.decode()
        if (decoded == null) assertTrue(source.source().readByteArray().contentEquals(bytes))
        decoded
    }

    @Test
    fun sizesAndPixels() = runTest {
        for (bitmap in listOf(true, false)) {
            val decoder = KanvasSvgDecoder.Factory(renderToBitmap = bitmap)
            for ((scale, width) in listOf(Scale.FIT to 30, Scale.FILL to 60)) {
                val options = Options(context, Size(30, 30), scale)
                val result = checkNotNull(decode(decoder = decoder, options = options))
                assertEquals(bitmap, result.isSampled)
                assertEquals(bitmap, result.image is BitmapImage)
                assertEquals(width, result.image.width)
                assertEquals(width / 2, result.image.height)
                val pixels = result.image.toBitmap()
                assertEquals(0xff000000.toInt(), pixels.pixel(width / 4, 5))
                assertEquals(0, pixels.pixel(width * 3 / 4, 5))
            }
        }
    }

    @Test
    fun respectsBitmapLimits() = runTest {
        val size = Size(500, Dimension.Undefined)
        assertEquals(80, decode(options = Options(context, size))?.image?.width)
        val extras = ImageRequest.Builder(context).maxBitmapSize(Size(32, 32)).build().extras
        assertEquals(32, decode(options = Options(context, size, extras = extras))?.image?.width)
    }

    @Test
    fun detectsAndDelegatesWithoutConsuming() = runTest {
        fun gzip(value: String) = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(value.encodeToByteArray()) }
        }.toByteArray()
        assertNull(decode("PNG".encodeToByteArray()))
        assertNull(decode("<svgdata/>".encodeToByteArray()))
        assertNull(decode("<html><svg/></html>".encodeToByteArray()))
        assertNull(decode(gzip("unrelated data")))
        assertEquals(40, decode(gzip(svg))?.image?.width)
        assertEquals(40, decode("  <!--icon-->$svg".encodeToByteArray())?.image?.width)
        assertEquals(40, decode((" ".repeat(1100) + svg).encodeToByteArray(), mime = "IMAGE/SVG+XML; charset=utf-8")?.image?.width)
    }

    @Test
    fun propagatesFailures() = runTest {
        val limited = KanvasSvgDecoder.Factory(parseOptions = SvgParseOptions { maxBytes = 16 })
        val error = assertFailsWith<SvgException> { decode(decoder = limited) }
        assertEquals(SvgFailureReason.InputLimitExceeded, error.reason)
        assertFailsWith<SvgException> { decode("<svg>".encodeToByteArray()) }
    }

    @Test
    fun requestColorsStaySeparateInMemoryCache() = runTest {
        fun request(color: Color) = ImageRequest.Builder(context)
            .data(svg.encodeToByteArray())
            .size(40, 20)
            .memoryCacheKey("icon")
            .kanvasSvg(currentColor = color)
            .build()
        val red = assertIs<SuccessResult>(loader.execute(request(Color.Red)))
        val blue = assertIs<SuccessResult>(loader.execute(request(Color.Blue)))
        assertFalse(red.memoryCacheKey == blue.memoryCacheKey)
        val cached = assertIs<SuccessResult>(loader.execute(request(Color.Red)))
        assertEquals(DataSource.MEMORY_CACHE, cached.dataSource)
        assertEquals(0xffff0000.toInt(), red.image.toBitmap().pixel(5, 5))
        assertEquals(0xff0000ff.toInt(), blue.image.toBitmap().pixel(5, 5))
    }
}
