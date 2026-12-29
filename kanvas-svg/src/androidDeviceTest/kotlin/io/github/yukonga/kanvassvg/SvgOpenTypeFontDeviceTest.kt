package io.github.yukonga.kanvassvg

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.util.Base64
import androidx.compose.ui.graphics.asAndroidBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SvgOpenTypeFontDeviceTest {
    @Test
    fun systemVariationCacheMatchesPlatformAndKeepsUnsupportedAxesUnapplied() {
        fun checkFace(base: Typeface, settings: String) {
            val choice = AndroidTypefaceChoice(base, null)
            fun paint() = Paint().apply {
                typeface = base
                textSize = 36f
            }
            val reference = paint()
            val supported = reference.setFontVariationSettings(settings)
            val first = paint()
            assertEquals(supported, first.applySvgFontVariations(choice, settings))
            val second = paint()
            assertEquals(supported, second.applySvgFontVariations(choice, settings))
            if (supported && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                assertSame(first.typeface, second.typeface)
            } else {
                assertEquals(reference.fontVariationSettings, second.fontVariationSettings)
            }
            val text = "Sample 123"
            assertEquals(reference.measureText(text), second.measureText(text), 0f)
        }
        for (settings in listOf("'wght' 675", "'wght' 350", "'ZZZZ' 42", "'wght' 675")) {
            checkFace(Typeface.SANS_SERIF, settings)
            checkFace(Typeface.MONOSPACE, settings)
        }
    }

    @Test
    fun repeatedSystemVariationsPreserveGlyphsAcrossSizesAndWeights() {
        val text = "Sample 123"
        fun Bitmap.readAndRecycle(): IntArray {
            try {
                val pixels = IntArray(width * height)
                getPixels(pixels, 0, width, 0, 0, width, height)
                return pixels
            } finally {
                recycle()
            }
        }

        fun platformPixels(weight: Int): IntArray {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                typeface = Typeface.SANS_SERIF
                textSize = 24f
                setFontVariationSettings("'wght' $weight")
            }
            val bitmap = Bitmap.createBitmap(180, 48, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).drawText(text, 2f, 38f, paint)
            return bitmap.readAndRecycle()
        }

        fun pixels(weight: Int, size: Int) = requireNotNull(renderSvgImage(
            """
            <svg xmlns="http://www.w3.org/2000/svg" width="180" height="48">
              <text x="2" y="38" font-family="sans-serif" font-size="$size"
                    style="font-variation-settings: 'wght' $weight">$text</text>
            </svg>
            """.trimIndent(), renderOptions = SvgRenderOptions { maxRasterScale = 1f },
        )).bitmap.asAndroidBitmap().readAndRecycle()

        val first = pixels(675, 24)
        assertFalse(first.contentEquals(pixels(675, 14)))
        // Only a fallback font might support wght, leaving these Latin glyphs unchanged.
        val lighter = pixels(350, 24)
        if (!platformPixels(675).contentEquals(platformPixels(350))) {
            assertFalse(first.contentEquals(lighter))
        }
        assertTrue(first.contentEquals(pixels(675, 24)))
    }

    @Test
    fun compositeFaceUsesOnlyTheRangeContainingTheCharacter() {
        val loads = mutableListOf<String>()
        val bitmap = requireNotNull(renderSvgImage("""
            <svg xmlns="http://www.w3.org/2000/svg" width="24" height="24">
                <style>
                    @font-face { font-family: Composite; src: url(included.ttf) format('truetype'); unicode-range: U+0056 }
                    @font-face { font-family: Composite; src: url(excluded.ttf) format('truetype'); unicode-range: U+0066 }
                </style>
                <text x="2" y="20" font-family="Composite" font-size="20">V</text>
            </svg>
        """.trimIndent(), renderOptions = SvgRenderOptions {
            maxRasterScale = 1f
            imageResolver = SvgImageResolver { href ->
                loads.add(href)
                SvgImageResource("font/ttf", fixture)
            }
        })).bitmap.asAndroidBitmap()
        try {
            assertEquals(listOf("included.ttf"), loads)
            assertEquals(Color.BLACK, bitmap.getPixel(5, 16))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(12, 10))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun repeatedTextUsesTheFontResolverOfEachRender() {
        fun labels(family: String) = requireNotNull(parseSvgDocument("""
            <svg xmlns="http://www.w3.org/2000/svg" width="64" height="48" font-family="$family" font-size="20"
                 style="font-feature-settings: 'liga' on">
                <text x="2" y="20">fi</text>
                <text x="60" y="42" text-anchor="end">fi</text>
            </svg>
        """.trimIndent()))
        val document = labels("RunFixture, sans-serif")
        val normal = SvgRenderOptions { maxRasterScale = 1f }
        val custom = SvgRenderOptions {
            maxRasterScale = 1f
            fontResolver = SvgFontResolver { family, _, _ -> fixture.takeIf { family == "RunFixture" } }
        }
        val branded = requireNotNull(document.render(custom)).bitmap.asAndroidBitmap()
        val fallback = requireNotNull(document.render(normal)).bitmap.asAndroidBitmap()
        val system = requireNotNull(labels("sans-serif").render(normal)).bitmap.asAndroidBitmap()
        try {
            assertEquals(Color.BLACK, branded.getPixel(7, 8))
            assertFalse(branded.sameAs(system))
            assertTrue(fallback.sameAs(system))
        } finally {
            branded.recycle()
            fallback.recycle()
            system.recycle()
        }
    }

    @Test
    fun openTypeSettingsAffectShapedGlyphsAndVariationMetrics() {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="32" height="128" font-family="Fixture" font-size="20">
              <g style="font-variant-ligatures: none">
                <text x="2" y="20">fi</text>
                <text x="2" y="40" style="font-feature-settings: 'liga' off, 'liga' on">fi</text>
              </g>
              <text x="2" y="60" style="font-variant-numeric: tabular-nums">0</text>
              <text x="2" y="80">V</text>
              <text x="2" y="100" style="font-variation-settings: 'TEST' 0, 'junk' 1, 'TEST' 4">V</text>
              <text x="30" y="120" text-anchor="end" style="font-variation-settings: 'TEST' 1">V</text>
            </svg>
        """.trimIndent().encodeToByteArray()
        val bitmap = requireNotNull(renderSvgImage(
            svg,
            SvgParseOptions { maxBytes = 16_384 },
            SvgRenderOptions {
                maxLayoutSide = 128
                maxRasterSide = 128
                fontResolver = SvgFontResolver { _, _, _ -> fixture }
            },
        )).bitmap.asAndroidBitmap()
        try {
            assertEquals(Color.BLACK, bitmap.getPixel(5, 16))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(7, 8))
            assertEquals(Color.BLACK, bitmap.getPixel(7, 28))
            assertEquals(Color.BLACK, bitmap.getPixel(7, 48))
            assertEquals(Color.BLACK, bitmap.getPixel(5, 76))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(13, 76))
            assertEquals(Color.BLACK, bitmap.getPixel(13, 96))
            assertEquals(Color.BLACK, bitmap.getPixel(17, 116))
        } finally {
            bitmap.recycle()
        }
    }
}

// The same TrueType fixture used by SvgOpenTypeFontRasterTest.
private val fixture = Base64.decode("""
    AAEAAAAPAIAAAwBwR1NVQm8ScK4AAASkAAAAykhWQVJA4UFlAAAFcAAAAENPUy8yRUJErQAAAXgAAABgU1RBVFVOU2wAAAW0
    AAAAHGNtYXABBADnAAAB/AAAAExmdmFyVFhUcgAABdAAAAAkZ2x5Zt8RtwgAAAJcAAAAzGd2YXLKmUfnAAAF9AAAAD5oZWFk
    WrOlMgAAAPwAAAA2aGhlYQamAvgAAAE0AAAAJGhtdHgWEgTiAAAB2AAAACRsb2NhAMwBAAAAAkgAAAAUbWF4cAALAAYAAAFY
    AAAAIG5hbWXbez8DAAADKAAAASlwb3N0NOeRGwAABFQAAABQAAEAAAABAABQRqMZXw889QADA+gAAAAAfCWwgAAAAAB8JbCA
    AGQAZALuAu4AAAADAAIAAAAAAAAAAQAAA1L/OAAAA1IAZABkAu4AAQAAAAAAAAAAAAAAAAAAAAkAAQAAAAkABAABAAAAAAAC
    AAAAAAAAAAAAAAAAAAAAAAADAnQBkAAFAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAA
    AAA/Pz8/AAAAMABpA1L/OAAAA1IAyAAAAAAAAAAAAAAAAAAAACAAAgJYAAACWABkAlgAZAJYAGQCWABkAlgAZAJYAGQDUgIm
    AlgAZAAAAAIAAAADAAAAFAADAAEAAAAUAAQAOAAAAAoACAACAAIAMABWAGYAaf//AAAAMABWAGYAaf///9X/sv+b/5kAAQAA
    AAAAAAAAAAAAAAAAAAwAGAAmADQAQABOAFoAZgABAGQAZAD6ASwAAwAANzUzFWSWZMjIAAABAGQAZAD6ASwAAwAANzUzFWSW
    ZMjIAAABAGQBwgGQAu4AAwAAExEhEWQBLAHCASz+1AAAAQBkAcIBkALuAAMAABMRIRFkASwBwgEs/tQAAAEAZABkAPoBLAAD
    AAA3NTMVZJZkyMgAAAEAZAHCAZAC7gADAAATESERZAEsAcIBLP7UAAABAiYAZALuASwAAwAAJTUzFQImyGTIyAABAGQAZAD6
    ASwAAwAANzUzFWSWZMjIAAAAAAwAlgABAAAAAAABABEAAAABAAAAAAACAAcAEQABAAAAAAADABEAAAABAAAAAAAEABEAAAAB
    AAAAAAAGAA8AGAABAAAAAAEAAAoAJwADAAEECQABACIAMQADAAEECQACAA4AUwADAAEECQADACIAMQADAAEECQAEACIAMQAD
    AAEECQAGAB4AYQADAAEECQEAABQAf0thbnZhcyBPVCBGaXh0dXJlUmVndWxhckthbnZhc09URml4dHVyZVRlc3QgU2hhcGUA
    SwBhAG4AdgBhAHMAIABPAFQAIABGAGkAeAB0AHUAcgBlAFIAZQBnAHUAbABhAHIASwBhAG4AdgBhAHMATwBUAEYAaQB4AHQA
    dQByAGUAVABlAHMAdAAgAFMAaABhAHAAZQAAAAACAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAkAAABJAEwAwAEC
    ABMBAwEEADkHZmYuZGxpZwl6ZXJvLnRudW0JemVyby5zYWx0AAEAAAAKACoAXAACREZMVAAObGF0bgAOAAQAAAAA//8ABAAA
    AAEAAgADAARkbGlnABpsaWdhACBzYWx0ACZ0bnVtACwAAAABAAEAAAABAAAAAAABAAMAAAABAAIABAAKACQARABSAAQAAAAB
    AAgAAQAsAAEACAABAAQAAwACAAIABAAAAAEACAABABIAAQAIAAEABAAEAAIAAQABAAEAAQABAAAAAQAIAAEAHAABAAMAAAAB
    AAgAAQAOAAEACAACAAcABgABAAEABQAAAAEAAAAAABQAAAA2AAAAAAAAAAAAAQAAAAwAAQAAABYAAQABAABAAEAAAAIAAQAB
    AAAAAADIAAAACQAAAAAAAAAAAQAAAQABAAgAAQAAABQAAAAAAAAAAlRFU1QBAAAAAAEAAAAQAAIAAQAUAAAACFRFU1QAAAAA
    AAAAAAABAAAAAAEAAAEAAAABAAAAAAAoAAkAAAAAACgAAAAAAAAAAAAAAAAAAAAAAAAAC4ABAAoAB4AAQAADAgECAoBBAcIA
    yIIAAA==
""", Base64.DEFAULT)
