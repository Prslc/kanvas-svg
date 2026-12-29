package io.github.yukonga.kanvassvg

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.DefaultAlpha
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.flow.first
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.roundToInt

/**
 * A Compose [Painter] that draws a [ParsedSvgDocument] driven by an [SvgAnimationController].
 *
 * Drawing subscribes directly to [SvgAnimationController.revision] inside [onDraw], invalidating only the draw phase
 * when timeline ticks, transitions, or pointer states change. Supports group [alpha] and [ColorFilter] tinting via
 * native `saveLayer`, matching [SvgPainter].
 *
 * A directly constructed painter contributes its CSS animation bounds to the shared controller until [close].
 * Call [close] when you stop using it. [rememberAnimatedSvgPainter] manages this lifetime automatically.
 * Changes to an external stylesheet take effect on the next draw; an idle painter does not poll its loader.
 */
@OptIn(ExperimentalAtomicApi::class)
public class AnimatedSvgPainter internal constructor(
    public val controller: SvgAnimationController,
    public val options: SvgRenderOptions,
    managed: Boolean,
) : Painter() {
    public constructor(
        controller: SvgAnimationController,
        options: SvgRenderOptions = SvgRenderOptions.Default,
    ) : this(controller, options, managed = false)

    // Remembered painters bind in an effect instead, never mutating the controller during composition.
    private var detach: (() -> Unit)? = if (managed) null else controller.attachPainter(options)

    internal fun attach() {
        if (detach == null) detach = controller.attachPainter(options)
    }

    /** Releases this painter's timeline registration. Other painters sharing [controller] remain registered. */
    public fun close() {
        detach?.invoke()
        detach = null
    }

    /** The document rendered by this painter. */
    public val document: ParsedSvgDocument
        get() = controller.document

    private val lastLinkRegions = AtomicReference<List<SvgLinkRegion>>(emptyList())
    private var currentAlpha: Float = DefaultAlpha
    private var currentColorFilter: ColorFilter? = null

    override val intrinsicSize: Size by lazy { computeSvgPainterIntrinsicSize(document, options) }

    /** Clickable `<a>` regions recorded during the most recent draw pass, in the painter's drawn coordinate space. */
    public val linkRegions: List<SvgLinkRegion>
        get() = lastLinkRegions.load()

    /** Returns the topmost clickable `<a>` region from the most recent draw pass containing `(x, y)`, or null. */
    public fun hitTest(x: Float, y: Float): SvgLinkRegion? =
        SvgLinkRegion.hitTest(lastLinkRegions.load(), x, y)

    override fun applyAlpha(alpha: Float): Boolean {
        currentAlpha = alpha
        return true
    }

    override fun applyColorFilter(colorFilter: ColorFilter?): Boolean {
        currentColorFilter = colorFilter
        return true
    }

    override fun DrawScope.onDraw() {
        // Subscribe the draw phase to timeline and interaction updates without recomposing the caller.
        @Suppress("UNUSED_EXPRESSION")
        controller.revision
        if (!size.width.isFinite() || !size.height.isFinite() || size.width <= 0f || size.height <= 0f) {
            lastLinkRegions.store(emptyList())
            return
        }
        if (!currentAlpha.isFinite() || currentAlpha <= 0f) {
            lastLinkRegions.store(emptyList())
            return
        }
        val alpha = currentAlpha.coerceIn(0f, 1f)
        val filter = currentColorFilter
        val sample = if (detach != null) controller.drawSample(options) else null
        val frameOptions = controller.frameOptions(options, sample)
        val execute = {
            when (val result = drawSvg(document, frameOptions)) {
                is SvgResult.Success -> {
                    lastLinkRegions.store(result.value)
                    if (sample?.resolved == true) controller.acceptDrawSample(options, sample)
                }
                is SvgResult.Failure -> lastLinkRegions.store(emptyList())
            }
        }
        if (alpha < 1f || filter != null) {
            withSvgPainterLayer(drawContext.canvas, size.width, size.height, alpha, filter, execute)
        } else {
            execute()
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is AnimatedSvgPainter && controller === other.controller && options == other.options

    override fun hashCode(): Int = 31 * controller.hashCode() + options.hashCode()

    override fun toString(): String = "AnimatedSvgPainter(controller=$controller, options=$options)"
}

/**
 * Remembers an [SvgAnimationController] for [document] and drives it with Compose's frame clock
 * strictly while [SvgAnimationController.needsFrames] is true. Static documents, paused timelines
 * without active transitions, and finished finite animations incur zero frame callbacks.
 *
 * Updating [loop] or [speed] on recomposition updates the remembered controller automatically.
 */
@Composable
public fun rememberSvgAnimationController(
    document: ParsedSvgDocument,
    autoPlay: Boolean = true,
    loop: Boolean = false,
    speed: Float = 1f,
): SvgAnimationController {
    val controller = remember(document) {
        SvgAnimationController(document, autoPlay = autoPlay).apply {
            this.loop = loop
            this.speed = speed
        }
    }
    LaunchedEffect(controller, loop) {
        controller.loop = loop
    }
    LaunchedEffect(controller, speed) {
        controller.speed = speed
    }
    DriveSvgAnimation(controller)
    return controller
}

/**
 * Remembers an [AnimatedSvgPainter] backed by an existing [controller] and [options],
 * attaching a frame driver whenever [controller] does not already have an active driver.
 */
@Composable
public fun rememberAnimatedSvgPainter(
    controller: SvgAnimationController,
    options: SvgRenderOptions = SvgRenderOptions.Default,
): AnimatedSvgPainter {
    DriveSvgAnimation(controller)
    return rememberBoundSvgPainter(controller, options)
}

/**
 * Remembers an [AnimatedSvgPainter] with an internally managed [SvgAnimationController] for [document].
 */
@Composable
public fun rememberAnimatedSvgPainter(
    document: ParsedSvgDocument,
    options: SvgRenderOptions = SvgRenderOptions.Default,
    autoPlay: Boolean = true,
    loop: Boolean = false,
    speed: Float = 1f,
): AnimatedSvgPainter {
    val controller = rememberSvgAnimationController(document, autoPlay = autoPlay, loop = loop, speed = speed)
    return rememberBoundSvgPainter(controller, options)
}

@Composable
private fun rememberBoundSvgPainter(controller: SvgAnimationController, options: SvgRenderOptions): AnimatedSvgPainter {
    val painter = remember(controller, options) { AnimatedSvgPainter(controller, options, managed = true) }
    DisposableEffect(painter) {
        painter.attach()
        onDispose { painter.close() }
    }
    return painter
}

@Composable
private fun DriveSvgAnimation(controller: SvgAnimationController) {
    LaunchedEffect(controller) { controller.observeTimelineChanges() }
    val ownerToken = remember { Any() }
    // derivedStateOf avoids per-frame recomposition while also reacting immediately when another
    // consumer sharing `controller` leaves composition and releases `frameDriverOwner`.
    val shouldDrive by remember(controller) {
        derivedStateOf {
            controller.needsFrames && (controller.frameDriverOwner == null || controller.frameDriverOwner === ownerToken)
        }
    }
    LaunchedEffect(controller, shouldDrive) {
        if (!shouldDrive) return@LaunchedEffect
        if (controller.frameDriverOwner != null && controller.frameDriverOwner !== ownerToken) return@LaunchedEffect
        controller.frameDriverOwner = ownerToken
        try {
            while (true) {
                if (!controller.needsFrames) {
                    // Wait for a same-frame / pre-recomposition flip back to true before exiting on cancellation.
                    snapshotFlow { controller.needsFrames }.first { it }
                }
                controller.resetFrameClock()
                while (controller.needsFrames) {
                    withFrameNanos { frameTimeNanos ->
                        controller.advance(frameTimeNanos)
                    }
                }
            }
        } finally {
            if (controller.frameDriverOwner === ownerToken) {
                controller.frameDriverOwner = null
            }
        }
    }
}

/**
 * Maps Compose pointer input inside a layout box drawn with [contentScale] and [alignment]
 * into SVG CSS layout coordinates and forwards hover, press, release, and exit events to [controller].
 *
 * Returns `this` unchanged when [SvgAnimationController.document] is in [SvgInput.Readme] mode or has
 * neither interactive selectors/SMIL events nor external stylesheets in [options].
 */
public fun Modifier.svgPointerInteraction(
    controller: SvgAnimationController,
    options: SvgRenderOptions = SvgRenderOptions.Default,
    contentScale: ContentScale = ContentScale.Fit,
    alignment: Alignment = Alignment.Center,
    layoutDirection: LayoutDirection = LayoutDirection.Ltr,
): Modifier {
    val doc = controller.document
    if (doc.input != SvgInput.Default) return this
    if (!doc.isInteractive && !options.mayChangeSvgSelectors()) return this
    return pointerInput(controller, options, contentScale, alignment, layoutDirection) {
        val intrinsic = computeSvgPainterIntrinsicSize(doc, options)
        var activePointerId: PointerId? = null
        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    val tracked = activePointerId?.let { id -> event.changes.firstOrNull { it.id == id } }
                    val change = tracked ?: event.changes.firstOrNull() ?: continue
                    val mapped = mapPointerToSvgLayout(
                        position = change.position,
                        containerSize = size,
                        intrinsicSize = intrinsic,
                        contentScale = contentScale,
                        alignment = alignment,
                        layoutDirection = layoutDirection,
                    )
                    when (event.type) {
                        PointerEventType.Enter, PointerEventType.Move -> {
                            if (activePointerId != null && change.id != activePointerId) continue
                            if (change.isConsumed) {
                                activePointerId = null
                                controller.pointerExit(options)
                            } else if (mapped != null) {
                                controller.pointerMove(mapped.x, mapped.y, options)
                            } else {
                                controller.pointerExit(options)
                            }
                        }

                        PointerEventType.Press -> {
                            if (activePointerId != null || change.isConsumed) continue
                            if (mapped != null) {
                                activePointerId = change.id
                                controller.pointerDown(mapped.x, mapped.y, options)
                            }
                        }

                        PointerEventType.Release -> {
                            if (activePointerId != null && change.id != activePointerId) continue
                            val wasTracked = activePointerId == change.id
                            activePointerId = null
                            if (!wasTracked || change.isConsumed) {
                                controller.pointerExit(options)
                            } else {
                                if (mapped != null) controller.pointerUp(mapped.x, mapped.y, options)
                                else controller.pointerExit(options)
                                if (change.type == PointerType.Touch) controller.pointerExit(options)
                            }
                        }

                        PointerEventType.Exit -> {
                            activePointerId = null
                            controller.pointerExit(options)
                        }
                    }
                }
            }
        } finally {
            controller.pointerExit(options)
        }
    }
}

internal fun mapPointerToSvgLayout(
    position: Offset,
    containerSize: IntSize,
    intrinsicSize: Size,
    contentScale: ContentScale,
    alignment: Alignment,
    layoutDirection: LayoutDirection,
): Offset? {
    val dstSize = containerSize.toSize()
    if (dstSize.width <= 0f || dstSize.height <= 0f) return null
    if (position.x < 0f || position.y < 0f || position.x > dstSize.width || position.y > dstSize.height) return null
    val srcSize = if (intrinsicSize != Size.Unspecified && intrinsicSize.width > 0f && intrinsicSize.height > 0f) {
        intrinsicSize
    } else {
        dstSize
    }
    val scale = contentScale.computeScaleFactor(srcSize, dstSize)
    if (!scale.scaleX.isFinite() || !scale.scaleY.isFinite() || scale.scaleX <= 0f || scale.scaleY <= 0f) return null
    val scaled = IntSize(
        (srcSize.width * scale.scaleX).roundToInt(),
        (srcSize.height * scale.scaleY).roundToInt(),
    )
    val topLeft = alignment.align(scaled, containerSize, layoutDirection)
    val svgX = (position.x - topLeft.x) / scale.scaleX
    val svgY = (position.y - topLeft.y) / scale.scaleY
    if (svgX < 0f || svgY < 0f || svgX > srcSize.width || svgY > srcSize.height) return null
    return Offset(x = svgX, y = svgY)
}
