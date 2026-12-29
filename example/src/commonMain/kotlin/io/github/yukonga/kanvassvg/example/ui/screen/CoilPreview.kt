package io.github.yukonga.kanvassvg.example.ui.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.ContentScale
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import io.github.yukonga.kanvassvg.SvgException
import io.github.yukonga.kanvassvg.SvgFailureReason
import io.github.yukonga.kanvassvg.SvgResult
import io.github.yukonga.kanvassvg.example.CoilPreviewInput
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

internal class CoilPreviewMetrics {
    var requestMs by mutableStateOf<Double?>(null)
    var firstDrawMs by mutableStateOf<Double?>(null)
    var output by mutableStateOf<String?>(null)
    var failure by mutableStateOf<SvgResult.Failure?>(null)
}

@Composable
internal fun CoilPreview(
    input: CoilPreviewInput,
    metrics: CoilPreviewMetrics,
    contentScale: ContentScale,
    modifier: Modifier,
) {
    val context = LocalPlatformContext.current
    val loader = remember(context) { ImageLoader.Builder(context).build() }
    DisposableEffect(loader) { onDispose { loader.shutdown() } }

    // A new factory can change rendering even when the source bytes are identical.
    key(input, metrics) {
        val request = remember(context) {
            ImageRequest.Builder(context).data(input.bytes).decoderFactory(input.decoder).build()
        }
        val start = remember { TimeSource.Monotonic.markNow() }
        AsyncImage(
            model = request,
            imageLoader = loader,
            contentDescription = "Coil SVG preview",
            contentScale = contentScale,
            modifier = modifier.drawWithContent {
                if (metrics.requestMs == null || metrics.firstDrawMs != null) {
                    drawContent()
                } else {
                    val mark = TimeSource.Monotonic.markNow()
                    drawContent()
                    metrics.firstDrawMs = mark.elapsedNow().toDouble(DurationUnit.MILLISECONDS)
                }
            },
            onLoading = {
                metrics.requestMs = null
                metrics.firstDrawMs = null
                metrics.output = null
            },
            onSuccess = {
                val image = it.result.image
                metrics.requestMs = start.elapsedNow().toDouble(DurationUnit.MILLISECONDS)
                metrics.output = "${image.width} × ${image.height}"
            },
            onError = {
                val cause = it.result.throwable
                metrics.failure = SvgResult.Failure(
                    (cause as? SvgException)?.reason ?: SvgFailureReason.RenderError,
                    cause.message,
                )
            },
        )
    }
}
