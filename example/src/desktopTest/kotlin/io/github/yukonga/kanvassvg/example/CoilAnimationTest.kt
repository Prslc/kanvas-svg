package io.github.yukonga.kanvassvg.example

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Density
import io.github.yukonga.kanvassvg.coil3.KanvasSvgAnimation
import io.github.yukonga.kanvassvg.coil3.rememberKanvasSvgAnimation
import io.github.yukonga.kanvassvg.example.ui.screen.CoilPreview
import io.github.yukonga.kanvassvg.example.ui.screen.CoilPreviewMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class CoilAnimationTest {
    private val smil = """<svg width="100" height="20"><rect width="20" height="20" fill="red">
        <animate attributeName="x" from="0" to="80" dur="1s" fill="freeze"/>
        </rect></svg>"""
    private val css = """<svg width="100" height="20"><style>
        @keyframes fade { from { opacity: 1 } to { opacity: 0 } }
        rect { animation: fade 1s linear infinite }
        </style><rect width="100" height="20" fill="blue"/></svg>"""

    private fun preview(xml: String): CoilPreviewInput {
        val snapshot = PlaygroundRenderSession().render(
            xml.encodeToByteArray(), PlaygroundRenderConfig(renderMode = RenderMode.CoilBitmap),
        )
        assertEquals(RenderMode.CoilVector, snapshot.renderMode)
        return assertNotNull(snapshot.coilInput)
    }

    @Test
    fun smilPausesResumesAndStopsAtEnd() {
        val input = preview(smil)
        val metrics = CoilPreviewMetrics()
        val active = mutableStateOf(true)
        lateinit var playback: KanvasSvgAnimation
        val scene = ImageComposeScene(100, 20, Density(1f)) {
            playback = rememberKanvasSvgAnimation(active = active.value)
            CoilPreview(input, metrics, ContentScale.Fit, Modifier.fillMaxSize(), playback)
        }
        try {
            val clock = Frames(scene)
            clock.await { playback.controller != null && metrics.firstDrawMs != null }
            val controller = assertNotNull(playback.controller)
            // The first Coil draw can precede registration with the Compose frame clock.
            clock.await { controller.currentTimeMillis > 0 }
            val pixels = clock.frame(500 - controller.currentTimeMillis)
            assertEquals(500L, controller.currentTimeMillis)
            assertEquals(0xffff0000.toInt(), pixels[1050])
            assertEquals(0, pixels[1005])
            active.value = false
            clock.frame()
            val paused = controller.currentTimeMillis
            clock.frame(3000)
            assertEquals(paused, controller.currentTimeMillis)
            active.value = true
            clock.frame()
            clock.frame()
            assertTrue(controller.currentTimeMillis < paused + 100)
            assertEquals(0xffff0000.toInt(), clock.frame(1000)[1090])
            assertEquals(1000L, controller.currentTimeMillis)
            assertFalse(controller.needsFrames)
        } finally {
            scene.close()
        }
        assertNull(playback.controller)
    }

    @Test
    fun cssSeekRedrawsWhilePausedAndStaticReplacementReleasesTheClock() {
        val input = mutableStateOf(preview(css))
        val metrics = CoilPreviewMetrics()
        lateinit var playback: KanvasSvgAnimation
        val scene = ImageComposeScene(100, 20, Density(1f)) {
            playback = rememberKanvasSvgAnimation(autoPlay = false)
            CoilPreview(input.value, metrics, ContentScale.Fit, Modifier.fillMaxSize(), playback)
        }
        try {
            val clock = Frames(scene)
            clock.await { playback.controller != null && metrics.firstDrawMs != null }
            val controller = assertNotNull(playback.controller)
            assertEquals(0xff0000ff.toInt(), clock.frame()[1050])
            controller.seekTo(500)
            val alpha = clock.frame()[1050] ushr 24
            assertTrue(alpha in 127..128, "Expected half opacity at 500ms, got $alpha")
            assertFalse(controller.needsFrames)
            val static = """<svg width="100" height="20"><rect width="100" height="20" fill="red"/></svg>"""
            input.value = assertNotNull(PlaygroundRenderSession().render(
                static.encodeToByteArray(), PlaygroundRenderConfig(renderMode = RenderMode.CoilBitmap),
            ).coilInput)
            clock.await { playback.controller == null && metrics.firstDrawMs != null }
            assertEquals(0xffff0000.toInt(), clock.frame()[1050])
        } finally {
            scene.close()
        }
    }

    @Test
    fun cssTargetsHaveIndependentClocksAndDetachOnReplacement() {
        val input = preview(css)
        val first = mutableStateOf(input)
        val metrics = CoilPreviewMetrics()
        val other = CoilPreviewMetrics()
        lateinit var playback: KanvasSvgAnimation
        lateinit var second: KanvasSvgAnimation
        val scene = ImageComposeScene(100, 20, Density(1f)) {
            second = rememberKanvasSvgAnimation(autoPlay = false)
            CoilPreview(input, other, ContentScale.Fit, Modifier.fillMaxSize(), second)
            playback = rememberKanvasSvgAnimation()
            CoilPreview(first.value, metrics, ContentScale.Fit, Modifier.fillMaxSize(), playback)
        }
        try {
            val clock = Frames(scene)
            clock.await { playback.controller != null && second.controller != null }
            val initial = assertNotNull(playback.controller)
            val independent = assertNotNull(second.controller)
            assertTrue(initial !== independent)
            clock.await { initial.currentTimeMillis > 0 }
            val start = initial.currentTimeMillis
            clock.frame(400)
            assertEquals(start + 400, initial.currentTimeMillis)
            assertEquals(0L, independent.currentTimeMillis)
            first.value = preview(smil)
            clock.await { playback.controller != null && playback.controller !== initial }
            val last = initial.currentTimeMillis
            clock.frame(200)
            assertEquals(last, initial.currentTimeMillis)
        } finally {
            scene.close()
        }
    }

    private class Frames(val scene: ImageComposeScene) {
        var time = 0L

        fun frame(ms: Long = 16): IntArray {
            time += ms * 1_000_000
            val pixels = IntArray(2000)
            scene.render(time).toComposeImageBitmap().readPixels(pixels)
            return pixels
        }

        fun await(ready: () -> Boolean) {
            repeat(200) {
                frame()
                if (ready()) return
                Thread.sleep(10)
            }
            error("Animation did not load")
        }
    }
}
