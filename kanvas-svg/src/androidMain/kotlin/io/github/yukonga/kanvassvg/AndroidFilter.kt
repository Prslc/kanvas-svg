package io.github.yukonga.kanvassvg

import android.annotation.TargetApi
import android.graphics.Bitmap as AndroidBitmap
import android.graphics.BitmapShader as AndroidBitmapShader
import android.graphics.BlendMode as AndroidBlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ColorSpace as AndroidColorSpace
import android.graphics.HardwareRenderer
import android.graphics.Paint as AndroidPaint
import android.graphics.Picture
import android.graphics.PixelFormat
import android.graphics.RecordingCanvas
import android.graphics.Rect as AndroidRect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader as AndroidShader
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.os.Build
import io.github.yukonga.kanvassvg.graphics.Bitmap
import io.github.yukonga.kanvassvg.graphics.BlendMode
import io.github.yukonga.kanvassvg.graphics.Canvas
import io.github.yukonga.kanvassvg.graphics.Color
import io.github.yukonga.kanvassvg.graphics.Matrix
import io.github.yukonga.kanvassvg.graphics.Rect
import io.github.yukonga.kanvassvg.graphics.RectF
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

// Amortize HardwareRenderer/ImageReader synchronization only on non-trivial offscreen surfaces.
private const val ANDROID_OFFSCREEN_GPU_MIN_PIXELS = 4_096L
private const val ANDROID_MORPHOLOGY_MAX_RADIUS = SvgFilterShaders.MAX_MORPHOLOGY_RADIUS
private const val ANDROID_PER_PRIMITIVE_MAX_OPS = 32

internal var androidTier1FilterExecutions: Int = 0
    private set
internal var androidTier2FilterExecutions: Int = 0
    private set

internal fun verifyAllAgslShadersCompile(): List<String> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return emptyList()
    return AndroidAgslShaders.verifyAllCompile()
}

internal actual fun tryPlatformCssFilter(
    functions: List<CssFilter.Function>,
    source: Bitmap,
    unitX: Float,
    unitY: Float,
    budget: SvgFilterBudget,
): Bitmap? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || functions.isEmpty()) return null
    val area = source.width.toLong() * source.height
    if (area < ANDROID_OFFSCREEN_GPU_MIN_PIXELS || area > MAX_FILTER_PIXELS) return null
    if (!unitX.isFinite() || !unitY.isFinite() || unitX < 0f || unitY < 0f) return null
    val effect = AndroidRenderEffectBuilder.buildCssEffect(functions, unitX, unitY) ?: return null
    val work = area * functions.size.toLong()
    budget.check(work)
    val result = AndroidRenderEffectBuilder.applyOffscreen(source, effect) ?: return null
    budget.charge(work)
    return result
}

internal actual fun tryPlatformSvgFilter(
    graph: PlatformSvgFilterGraph,
    source: Bitmap,
    budget: SvgFilterBudget,
): Bitmap? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    if (graph.width != source.width || graph.height != source.height) return null
    // Both offscreen executors sample the whole source bitmap, including any edge padding.
    if (!graph.sourceRegion.coversSurface(graph)) return null
    val area = source.width.toLong() * source.height
    if (area < ANDROID_OFFSCREEN_GPU_MIN_PIXELS || area > MAX_FILTER_PIXELS) return null
    // Tier 1: zero-intermediate single-pass RenderEffect DAG.
    val effect = AndroidRenderEffectBuilder.buildSvgEffect(graph)
    if (effect != null) {
        budget.check(graph.estimatedWork)
        val result = AndroidRenderEffectBuilder.applyOffscreen(source, effect) ?: return null
        budget.charge(graph.estimatedWork)
        androidTier1FilterExecutions++
        return result
    }
    // Tier 2 (API 33+): multi-input & per-primitive subregion AGSL executor over GPU HardwareBuffers.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        AndroidPerPrimitiveGpuExecutor.canExecute(graph)
    ) {
        budget.check(graph.estimatedWork)
        val result = AndroidPerPrimitiveGpuExecutor.applyOffscreen(graph, source) ?: return null
        budget.charge(graph.estimatedWork)
        androidTier2FilterExecutions++
        return result
    }
    return null
}

private fun BlendMode.toAndroidBlendMode(): AndroidBlendMode = when (this) {
    BlendMode.SRC -> AndroidBlendMode.SRC
    BlendMode.SRC_OVER -> AndroidBlendMode.SRC_OVER
    BlendMode.DST_IN -> AndroidBlendMode.DST_IN
    BlendMode.MULTIPLY -> AndroidBlendMode.MULTIPLY
    BlendMode.SCREEN -> AndroidBlendMode.SCREEN
    BlendMode.OVERLAY -> AndroidBlendMode.OVERLAY
    BlendMode.DARKEN -> AndroidBlendMode.DARKEN
    BlendMode.LIGHTEN -> AndroidBlendMode.LIGHTEN
    BlendMode.COLOR_DODGE -> AndroidBlendMode.COLOR_DODGE
    BlendMode.COLOR_BURN -> AndroidBlendMode.COLOR_BURN
    BlendMode.HARD_LIGHT -> AndroidBlendMode.HARD_LIGHT
    BlendMode.SOFT_LIGHT -> AndroidBlendMode.SOFT_LIGHT
    BlendMode.DIFFERENCE -> AndroidBlendMode.DIFFERENCE
    BlendMode.EXCLUSION -> AndroidBlendMode.EXCLUSION
    BlendMode.HUE -> AndroidBlendMode.HUE
    BlendMode.SATURATION -> AndroidBlendMode.SATURATION
    BlendMode.COLOR -> AndroidBlendMode.COLOR
    BlendMode.LUMINOSITY -> AndroidBlendMode.LUMINOSITY
}

/**
 * Reuses a single offscreen [HardwareRenderer] across offscreen and Tier 2 filter passes,
 * avoiding 10-30ms of EGL/Vulkan context creation and teardown on every filter invocation.
 */
private object SharedOffscreenHardwareRenderer {
    private val lock = Any()
    private var renderer: HardwareRenderer? = null

    // Only HWUI submission is serialized. Recording, callbacks and readback never hold this lock.
    fun submit(node: RenderNode, reader: ImageReader): Boolean = synchronized(lock) {
        val current = renderer ?: HardwareRenderer().apply { isOpaque = false }.also { renderer = it }
        var complete = false
        try {
            current.setSurface(reader.surface)
            current.setContentRoot(node)
            val sync = current.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            current.setContentRoot(null)
            current.setSurface(null)
            complete = sync == HardwareRenderer.SYNC_OK || sync == HardwareRenderer.SYNC_REDRAW_REQUESTED
            complete
        } finally {
            if (!complete) {
                renderer = null
                current.destroy()
            }
        }
    }
}

internal actual fun tryDrawWithPlatformCssFilter(
    canvas: Canvas,
    region: RectF,
    functions: List<CssFilter.Function>,
    alpha: Float,
    blend: BlendMode?,
    budget: SvgFilterBudget,
    drawSource: (Canvas, Matrix?) -> Unit,
): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !canvas.isHardwareAccelerated || functions.isEmpty()) {
        return false
    }
    val matrix = Matrix().also(canvas::getMatrix)
    val axes = floatArrayOf(1f, 0f, 0f, 1f)
    matrix.mapVectors(axes)
    val scaleX = hypot(axes[0], axes[1])
    val scaleY = hypot(axes[2], axes[3])
    if (!scaleX.isFinite() || !scaleY.isFinite() || scaleX <= 0f || scaleY <= 0f) return false

    if (isAxisAlignedPositiveScale(matrix)) {
        val deviceBounds = RectF(region).apply(matrix::mapRect)
        val left = floor(deviceBounds.left).toInt()
        val top = floor(deviceBounds.top).toInt()
        val width = (ceil(deviceBounds.right).toInt() - left).coerceAtLeast(0)
        val height = (ceil(deviceBounds.bottom).toInt() - top).coerceAtLeast(0)
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_FILTER_PIXELS) return false

        val effect = AndroidRenderEffectBuilder.buildCssEffect(functions, scaleX, scaleY) ?: return false
        budget.charge(width.toLong() * height * functions.size.toLong())
        return AndroidRenderEffectBuilder.drawDirectOnHardwareCanvas(
            canvas = canvas,
            deviceLeft = left,
            deviceTop = top,
            deviceWidth = width,
            deviceHeight = height,
            userToDevice = matrix,
            effect = effect,
            alpha = alpha,
            blend = blend,
            drawSource = drawSource,
        )
    }

    // General 2D transform (rotation, flip, skew): run the RenderEffect in the RenderNode's
    // scaled user-space grid and composite it through the parent canvas's GPU transform.
    val localW = ceil(region.width() * scaleX).toInt()
    val localH = ceil(region.height() * scaleY).toInt()
    if (localW <= 0 || localH <= 0 || localW.toLong() * localH > MAX_FILTER_PIXELS) return false
    val effect = AndroidRenderEffectBuilder.buildCssEffect(functions, scaleX, scaleY) ?: return false
    budget.charge(localW.toLong() * localH * functions.size.toLong())
    return AndroidRenderEffectBuilder.drawDirectLocalOnHardwareCanvas(
        canvas = canvas,
        region = region,
        scaleX = scaleX,
        scaleY = scaleY,
        localWidth = localW,
        localHeight = localH,
        userToDevice = matrix,
        effect = effect,
        alpha = alpha,
        blend = blend,
        drawSource = drawSource,
    )
}

internal actual fun tryDrawWithPlatformSvgFilter(
    canvas: Canvas,
    region: RectF,
    graph: PlatformSvgFilterGraph,
    scaleX: Float,
    scaleY: Float,
    alpha: Float,
    blend: BlendMode?,
    budget: SvgFilterBudget,
    drawSource: (Canvas, Matrix?) -> Unit,
): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !canvas.isHardwareAccelerated) return false
    if (!scaleX.isFinite() || !scaleY.isFinite() || scaleX <= 0f || scaleY <= 0f) return false
    val matrix = Matrix().also(canvas::getMatrix)
    val axisAligned = isAxisAlignedPositiveScale(matrix)

    if (axisAligned) {
        val deviceBounds = RectF(region).apply(matrix::mapRect)
        val left = floor(deviceBounds.left).toInt()
        val top = floor(deviceBounds.top).toInt()
        val width = (ceil(deviceBounds.right).toInt() - left).coerceAtLeast(0)
        val height = (ceil(deviceBounds.bottom).toInt() - top).coerceAtLeast(0)
        if (width != graph.width || height != graph.height || width.toLong() * height > MAX_FILTER_PIXELS) return false
        // The recording, intermediate masks and shader inputs share the same pixel-center clip.
        val clip = graph.sourceRegion.takeUnless { it.coversSurface(graph) }

        // Tier 1: zero-intermediate single-pass RenderEffect directly on hardware RenderNode.
        val effect = AndroidRenderEffectBuilder.buildSvgEffect(graph, direct = true)
        if (effect != null) {
            budget.charge(graph.estimatedWork)
            val drawn = AndroidRenderEffectBuilder.drawDirectOnHardwareCanvas(
                canvas = canvas,
                deviceLeft = left,
                deviceTop = top,
                deviceWidth = width,
                deviceHeight = height,
                userToDevice = matrix,
                effect = effect,
                alpha = alpha,
                blend = blend,
                drawSource = drawSource,
                clip = clip,
            )
            if (drawn) androidTier1FilterExecutions++
            return drawn
        }

        // Fuse source-only multi-input shaders into the parent frame. Other Tier 2 graphs use
        // the common offscreen path: it keeps the source available if any GPU pass fails.
        val area = width.toLong() * height
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            area >= ANDROID_OFFSCREEN_GPU_MIN_PIXELS &&
            AndroidPerPrimitiveGpuExecutor.canExecute(graph)
        ) {
            budget.check(graph.estimatedWork)
            val drawn = AndroidPerPrimitiveGpuExecutor.drawDirect(
                canvas = canvas,
                deviceLeft = left,
                deviceTop = top,
                deviceWidth = width,
                deviceHeight = height,
                userToDevice = matrix,
                graph = graph,
                alpha = alpha,
                blend = blend,
                drawSource = drawSource,
                clip = clip,
            )
            if (drawn) {
                budget.charge(graph.estimatedWork)
                androidTier2FilterExecutions++
                return true
            }
        }
        return false
    }

    // General 2D transform (rotation, flip, skew): execute Tier 1 RenderEffect directly on GPU RenderNode.
    val localW = graph.width
    val localH = graph.height
    if (localW <= 0 || localH <= 0 || localW.toLong() * localH > MAX_FILTER_PIXELS) return false
    val effect = AndroidRenderEffectBuilder.buildSvgEffect(graph, direct = true) ?: return false
    budget.charge(graph.estimatedWork)
    val drawn = AndroidRenderEffectBuilder.drawDirectLocalOnHardwareCanvas(
        canvas = canvas,
        region = region,
        scaleX = scaleX,
        scaleY = scaleY,
        localWidth = localW,
        localHeight = localH,
        userToDevice = matrix,
        effect = effect,
        alpha = alpha,
        blend = blend,
        drawSource = drawSource,
    )
    if (drawn) androidTier1FilterExecutions++
    return drawn
}

// HWUI maps a positive radius r to sigma = 0.57735r + 0.5. Small positive deviations
// cannot be represented; decline the whole graph before drawing its source.
private fun supportedSigma(sigma: Float): Boolean = sigma == 0f || sigma > 0.5f && sigma <= MAX_PLATFORM_BLUR_SIGMA

private fun blurRadius(sigma: Float): Float = if (sigma == 0f) 0f else (sigma - 0.5f) / 0.57735f

private fun Rect.coversSurface(graph: PlatformSvgFilterGraph): Boolean =
    left == 0 && top == 0 && right == graph.width && bottom == graph.height

private fun PlatformFilterOp.supportsAndroidBlur(): Boolean = when (this) {
    is PlatformFilterOp.GaussianBlur -> edgeMode != PlatformFilterEdgeMode.WRAP && supportedSigma(sigmaX) && supportedSigma(sigmaY)
    is PlatformFilterOp.DropShadow -> supportedSigma(sigmaX) && supportedSigma(sigmaY)
    else -> true
}

private val androidSourceAlphaMatrix = ColorMatrix(
    floatArrayOf(
        0f, 0f, 0f, 0f, 0f,
        0f, 0f, 0f, 0f, 0f,
        0f, 0f, 0f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
    ),
)

private fun FloatArray.toAndroidColorMatrix(): ColorMatrix {
    val scaled = copyOf()
    scaled[4] *= 255f
    scaled[9] *= 255f
    scaled[14] *= 255f
    scaled[19] *= 255f
    return ColorMatrix(scaled)
}

@TargetApi(Build.VERSION_CODES.S)
private object AndroidRenderEffectBuilder {
    fun buildCssEffect(functions: List<CssFilter.Function>, unitX: Float, unitY: Float): RenderEffect? {
        var current: RenderEffect? = null
        for (function in functions) {
            current = when (function) {
                is CssFilter.Blur -> {
                    val sx = function.sigma * unitX
                    val sy = function.sigma * unitY
                    if (!supportedSigma(sx) || !supportedSigma(sy)) return null
                    if (sx <= 0f && sy <= 0f) current
                    else blurEffect(sx, sy, AndroidShader.TileMode.DECAL, current)
                }
                is CssFilter.Shadow -> {
                    val sx = function.sigma * unitX
                    val sy = function.sigma * unitY
                    if (!supportedSigma(sx) || !supportedSigma(sy)) return null
                    dropShadowEffect(
                        dx = function.dx * unitX,
                        dy = function.dy * unitY,
                        sx = sx,
                        sy = sy,
                        colorArgb = function.color,
                        input = current,
                    )
                }
                is CssFilter.Adjustment -> {
                    val m = cssFilterMatrix20(function).toAndroidColorMatrix()
                    val cf = ColorMatrixColorFilter(m)
                    if (current == null) RenderEffect.createColorFilterEffect(cf)
                    else RenderEffect.createColorFilterEffect(cf, current)
                }
            }
        }
        return current
    }

    fun buildSvgEffect(graph: PlatformSvgFilterGraph, direct: Boolean = false): RenderEffect? {
        // RenderEffect can apply one common clip. When the node has padding, only use operations
        // that explicitly honor it; e.g. CLAMP on the node would extend the padding instead.
        val clip = graph.sourceRegion.takeUnless { it.coversSurface(graph) }
        for (op in graph.ops) {
            if (op.region != graph.sourceRegion || !op.supportsAndroidBlur()) return null
            if (clip != null && op !is PlatformFilterOp.Offset && op !is PlatformFilterOp.Morphology) return null
            // Procedural RenderEffect inputs are in the destination's working space. Use the
            // raw-input fused shader or an sRGB offscreen for arithmetic on hardware canvases.
            if (direct && op is PlatformFilterOp.Composite && op.operator == "arithmetic") return null
        }
        val crop = if (graph.needsIntermediateCrop) cropMask(graph.width, graph.height, clip) else null

        val hasAgsl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        var sourceAlpha: RenderEffect? = null
        val results = arrayOfNulls<RenderEffect>(graph.ops.size)
        // Zero-input procedural shaders (feTurbulence, feFlood) can feed two-input AGSL ops directly.
        val proceduralShaders = arrayOfNulls<AndroidShader>(graph.ops.size)

        fun inputEffect(ref: Int): RenderEffect? = when (ref) {
            PLATFORM_FILTER_SOURCE_GRAPHIC -> null
            PLATFORM_FILTER_SOURCE_ALPHA -> sourceAlpha ?: RenderEffect.createColorFilterEffect(
                ColorMatrixColorFilter(androidSourceAlphaMatrix),
            ).also { sourceAlpha = it }
            else -> results[ref]
        }

        fun nonNullEffect(ref: Int): RenderEffect =
            inputEffect(ref) ?: RenderEffect.createOffsetEffect(0f, 0f)

        fun linearInput(ref: Int): RenderEffect? = when {
            graph.isAlphaOnly(ref) -> nonNullEffect(ref)
            hasAgsl -> AndroidAgslShaders.srgbToLinearEffect(inputEffect(ref))
            else -> null
        }

        fun toSrgb(input: RenderEffect): RenderEffect? =
            if (!hasAgsl) null else AndroidAgslShaders.linearToSrgbEffect(input)

        for ((index, op) in graph.ops.withIndex()) {
            val built: RenderEffect = when (op) {
                is PlatformFilterOp.Flood -> {
                    val shader = android.graphics.LinearGradient(
                        0f, 0f, 1f, 0f, op.colorArgb, op.colorArgb, AndroidShader.TileMode.CLAMP,
                    )
                    proceduralShaders[index] = shader
                    RenderEffect.createShaderEffect(shader)
                }
                is PlatformFilterOp.Offset -> {
                    val input = inputEffect(op.input)
                    if (input == null) RenderEffect.createOffsetEffect(op.dx, op.dy)
                    else RenderEffect.createOffsetEffect(op.dx, op.dy, input)
                }
                is PlatformFilterOp.GaussianBlur -> {
                    val tile = if (op.edgeMode == PlatformFilterEdgeMode.DUPLICATE) {
                        AndroidShader.TileMode.CLAMP
                    } else {
                        AndroidShader.TileMode.DECAL
                    }
                    if (op.sigmaX <= 0f && op.sigmaY <= 0f) {
                        nonNullEffect(op.input)
                    } else if (op.srgb || graph.isAlphaOnly(op.input)) {
                        blurEffect(op.sigmaX, op.sigmaY, tile, inputEffect(op.input))
                    } else {
                        val linIn = linearInput(op.input) ?: return null
                        val blurred = blurEffect(op.sigmaX, op.sigmaY, tile, linIn)
                        toSrgb(blurred) ?: return null
                    }
                }
                is PlatformFilterOp.DropShadow -> {
                    val mask = shadowCrop(op, graph.width, graph.height, crop, clip)
                    if (op.srgb) {
                        dropShadowEffect(op.dx, op.dy, op.sigmaX, op.sigmaY, op.colorArgb, inputEffect(op.input), mask)
                    } else {
                        val linIn = linearInput(op.input) ?: return null
                        val fa = Color.alpha(op.colorArgb)
                        val linR = (svgSrgbToLinearChannel(Color.red(op.colorArgb) / 255.0) * 255.0).roundToInt().coerceIn(0, 255)
                        val linG = (svgSrgbToLinearChannel(Color.green(op.colorArgb) / 255.0) * 255.0).roundToInt().coerceIn(0, 255)
                        val linB = (svgSrgbToLinearChannel(Color.blue(op.colorArgb) / 255.0) * 255.0).roundToInt().coerceIn(0, 255)
                        val linFlood = Color.argb(fa, linR, linG, linB)
                        val shadowed = dropShadowEffect(op.dx, op.dy, op.sigmaX, op.sigmaY, linFlood, linIn, mask)
                        toSrgb(shadowed) ?: return null
                    }
                }
                is PlatformFilterOp.ColorMatrix -> {
                    if (op.srgb) {
                        val cf = ColorMatrixColorFilter(op.matrix.toAndroidColorMatrix())
                        val input = inputEffect(op.input)
                        if (input == null) RenderEffect.createColorFilterEffect(cf)
                        else RenderEffect.createColorFilterEffect(cf, input)
                    } else if (hasAgsl) {
                        AndroidAgslShaders.linearColorMatrixEffect(op.matrix, inputEffect(op.input)) ?: return null
                    } else {
                        return null
                    }
                }
                is PlatformFilterOp.ComponentTransfer -> {
                    if (op.isIdentity) {
                        nonNullEffect(op.input)
                    } else if (hasAgsl) {
                        AndroidAgslShaders.componentTransferEffect(op, inputEffect(op.input)) ?: return null
                    } else {
                        return null
                    }
                }
                is PlatformFilterOp.Blend -> {
                    val mode = op.mode.toAndroidBlendMode()
                    if (op.srgb) {
                        RenderEffect.createBlendModeEffect(nonNullEffect(op.second), nonNullEffect(op.first), mode)
                    } else {
                        val linFirst = linearInput(op.first) ?: return null
                        val linSecond = linearInput(op.second) ?: return null
                        val blended = RenderEffect.createBlendModeEffect(linSecond, linFirst, mode)
                        toSrgb(blended) ?: return null
                    }
                }
                is PlatformFilterOp.Composite -> {
                    if (op.operator == "arithmetic") {
                        if (!hasAgsl) return null
                        val secondProc = if (op.second >= 0) proceduralShaders[op.second] else null
                        val firstProc = if (op.first >= 0) proceduralShaders[op.first] else null
                        when {
                            secondProc != null -> AndroidAgslShaders.arithmeticEffectWithFixedSecond(
                                op, secondProc, inputEffect(op.first),
                            ) ?: return null
                            firstProc != null -> AndroidAgslShaders.arithmeticEffectWithFixedFirst(
                                op, firstProc, inputEffect(op.second),
                            ) ?: return null
                            else -> return null
                        }
                    } else {
                        val mode = when (op.operator) {
                            "over" -> AndroidBlendMode.SRC_OVER
                            "in" -> AndroidBlendMode.SRC_IN
                            "out" -> AndroidBlendMode.SRC_OUT
                            "atop" -> AndroidBlendMode.SRC_ATOP
                            "xor" -> AndroidBlendMode.XOR
                            "lighter" -> AndroidBlendMode.PLUS
                            else -> return null
                        }
                        if (op.srgb) {
                            RenderEffect.createBlendModeEffect(nonNullEffect(op.second), nonNullEffect(op.first), mode)
                        } else {
                            val linFirst = linearInput(op.first) ?: return null
                            val linSecond = linearInput(op.second) ?: return null
                            val composited = RenderEffect.createBlendModeEffect(linSecond, linFirst, mode)
                            toSrgb(composited) ?: return null
                        }
                    }
                }
                is PlatformFilterOp.Merge -> {
                    if (op.inputs.isEmpty()) return null
                    if (op.srgb || graph.isAlphaOnly(index)) {
                        var merged = nonNullEffect(op.inputs[0])
                        for (i in 1 until op.inputs.size) {
                            merged = RenderEffect.createBlendModeEffect(merged, nonNullEffect(op.inputs[i]), AndroidBlendMode.SRC_OVER)
                        }
                        merged
                    } else {
                        var merged = linearInput(op.inputs[0]) ?: return null
                        for (i in 1 until op.inputs.size) {
                            val layer = linearInput(op.inputs[i]) ?: return null
                            merged = RenderEffect.createBlendModeEffect(merged, layer, AndroidBlendMode.SRC_OVER)
                        }
                        toSrgb(merged) ?: return null
                    }
                }
                is PlatformFilterOp.Morphology -> {
                    if (op.radiusX <= 0 && op.radiusY <= 0) {
                        nonNullEffect(op.input)
                    } else if (hasAgsl && op.radiusX <= ANDROID_MORPHOLOGY_MAX_RADIUS && op.radiusY <= ANDROID_MORPHOLOGY_MAX_RADIUS) {
                        AndroidAgslShaders.morphologyEffect(op, graph.sourceRegion, inputEffect(op.input)) ?: return null
                    } else {
                        return null
                    }
                }
                is PlatformFilterOp.Turbulence -> {
                    if (!hasAgsl) return null
                    val shader = AndroidAgslShaders.turbulenceShader(op) ?: return null
                    proceduralShaders[index] = shader
                    RenderEffect.createShaderEffect(shader)
                }
                is PlatformFilterOp.DisplacementMap -> {
                    if (!hasAgsl) return null
                    val mapShader = if (op.map >= 0) proceduralShaders[op.map] else null
                    if (mapShader == null) return null
                    AndroidAgslShaders.displacementMapEffect(op, mapShader, inputEffect(op.input)) ?: return null
                }
                is PlatformFilterOp.ConvolveMatrix -> {
                    if (!hasAgsl) return null
                    AndroidAgslShaders.convolveMatrixEffect(op, inputEffect(op.input)) ?: return null
                }
                is PlatformFilterOp.Lighting -> {
                    if (!hasAgsl) return null
                    AndroidAgslShaders.lightingEffect(op, inputEffect(op.input)) ?: return null
                }
                is PlatformFilterOp.Tile -> {
                    if (!hasAgsl) return null
                    AndroidAgslShaders.tileEffect(op, inputEffect(op.input)) ?: return null
                }
            }
            results[index] = if (crop != null && graph.needsCrop(index)) {
                RenderEffect.createBlendModeEffect(crop, built, AndroidBlendMode.SRC_IN)
            } else built
        }
        return results[graph.outputIndex]
    }

    fun drawDirectOnHardwareCanvas(
        canvas: Canvas,
        deviceLeft: Int,
        deviceTop: Int,
        deviceWidth: Int,
        deviceHeight: Int,
        userToDevice: Matrix,
        effect: RenderEffect,
        alpha: Float,
        blend: BlendMode?,
        drawSource: (Canvas, Matrix?) -> Unit,
        clip: Rect? = null,
    ): Boolean {
        val node = RenderNode("KanvasSvgFilter").apply {
            setPosition(0, 0, deviceWidth, deviceHeight)
            setClipToBounds(true)
            this.alpha = alpha.coerceIn(0f, 1f)
            setRenderEffect(effect)
        }
        val deviceToParent = Matrix().apply { setTranslate(deviceLeft.toFloat(), deviceTop.toFloat()) }
        val recording = node.beginRecording(deviceWidth, deviceHeight)
        try {
            val wrapped = Canvas(recording, deviceWidth, deviceHeight, ownsCanvas = true)
            if (clip != null) wrapped.clipRect(clip)
            wrapped.translate(-deviceLeft.toFloat(), -deviceTop.toFloat())
            wrapped.concat(userToDevice)
            drawSource(wrapped, deviceToParent)
        } finally {
            node.endRecording()
        }
        val save = canvas.save()
        try {
            canvas.setMatrix(null)
            canvas.translate(deviceLeft.toFloat(), deviceTop.toFloat())
            if (clip != null) canvas.clipRect(clip)
            if (blend != null && blend != BlendMode.SRC_OVER) {
                val paint = AndroidPaint().apply { blendMode = blend.toAndroidBlendMode() }
                val layer = canvas.native.saveLayer(0f, 0f, deviceWidth.toFloat(), deviceHeight.toFloat(), paint)
                try {
                    canvas.native.drawRenderNode(node)
                } finally {
                    canvas.native.restoreToCount(layer)
                }
            } else {
                canvas.native.drawRenderNode(node)
            }
        } finally {
            canvas.restoreToCount(save)
        }
        return true
    }

    fun drawDirectLocalOnHardwareCanvas(
        canvas: Canvas,
        region: RectF,
        scaleX: Float,
        scaleY: Float,
        localWidth: Int,
        localHeight: Int,
        userToDevice: Matrix,
        effect: RenderEffect,
        alpha: Float,
        blend: BlendMode?,
        drawSource: (Canvas, Matrix?) -> Unit,
    ): Boolean {
        val node = RenderNode("KanvasSvgFilter").apply {
            setPosition(0, 0, localWidth, localHeight)
            setClipToBounds(true)
            this.alpha = alpha.coerceIn(0f, 1f)
            setRenderEffect(effect)
        }
        val deviceToParent = Matrix().apply {
            setTranslate(region.left, region.top)
            preScale(1f / scaleX, 1f / scaleY)
            postConcat(userToDevice)
        }
        val recording = node.beginRecording(localWidth, localHeight)
        try {
            val wrapped = Canvas(recording, localWidth, localHeight, ownsCanvas = true)
            wrapped.scale(scaleX, scaleY)
            wrapped.translate(-region.left, -region.top)
            drawSource(wrapped, deviceToParent)
        } finally {
            node.endRecording()
        }
        val save = canvas.save()
        try {
            canvas.translate(region.left, region.top)
            canvas.scale(1f / scaleX, 1f / scaleY)
            canvas.clipRect(0f, 0f, region.width() * scaleX, region.height() * scaleY)
            if (blend != null && blend != BlendMode.SRC_OVER) {
                val paint = AndroidPaint().apply { blendMode = blend.toAndroidBlendMode() }
                val layer = canvas.native.saveLayer(0f, 0f, localWidth.toFloat(), localHeight.toFloat(), paint)
                try {
                    canvas.native.drawRenderNode(node)
                } finally {
                    canvas.native.restoreToCount(layer)
                }
            } else {
                canvas.native.drawRenderNode(node)
            }
        } finally {
            canvas.restoreToCount(save)
        }
        return true
    }

    fun applyOffscreen(source: Bitmap, effect: RenderEffect): Bitmap? {
        val width = source.width
        val height = source.height
        val usage = HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
        val reader = try {
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 1, usage)
        } catch (_: RuntimeException) {
            return null
        }
        try {
            val node = RenderNode("KanvasSvgOffscreenFilter").apply {
                setPosition(0, 0, width, height)
                setClipToBounds(true)
                setRenderEffect(effect)
            }
            val recording = node.beginRecording(width, height)
            try {
                recording.drawBitmap(source.native, 0f, 0f, null)
            } finally {
                node.endRecording()
            }
            if (!SharedOffscreenHardwareRenderer.submit(node, reader)) return null
            val image = reader.acquireNextImage() ?: return null
            image.use {
                val buffer = image.hardwareBuffer ?: return null
                buffer.use {
                    val bitmap = AndroidBitmap.wrapHardwareBuffer(buffer, AndroidColorSpace.get(AndroidColorSpace.Named.SRGB))
                        ?: return null
                    try {
                        val copy = bitmap.copy(AndroidBitmap.Config.ARGB_8888, true) ?: return null
                        copy.density = source.native.density
                        return Bitmap(copy)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        } catch (_: RuntimeException) {
            return null
        } finally {
            reader.close()
        }
    }

    // RenderEffect has no crop primitive. SRC_IN against a bounded opaque image clips
    // intermediate results before a later spatial primitive can sample them out of bounds.
    private val opaquePixel by lazy {
        AndroidBitmap.createBitmap(intArrayOf(-1), 1, 1, AndroidBitmap.Config.ARGB_8888)
    }

    private fun cropMask(width: Int, height: Int, clip: Rect? = null): RenderEffect {
        val bounds = if (clip == null) AndroidRect(0, 0, width, height) else AndroidRect(clip.left, clip.top, clip.right, clip.bottom)
        return RenderEffect.createBitmapEffect(opaquePixel, null, bounds)
    }

    // SVG clips the intermediate shadow blur before offsetting it. CSS drop-shadow does not.
    fun shadowCrop(
        op: PlatformFilterOp.DropShadow,
        width: Int,
        height: Int,
        crop: RenderEffect? = null,
        clip: Rect? = null,
    ): RenderEffect? = if ((op.dx != 0f || op.dy != 0f) && (op.sigmaX > 0f || op.sigmaY > 0f)) {
        crop ?: cropMask(width, height, clip)
    } else null

    fun blurEffect(sx: Float, sy: Float, tile: AndroidShader.TileMode, input: RenderEffect?): RenderEffect {
        val rx = blurRadius(sx)
        val ry = blurRadius(sy)
        return if (input == null) RenderEffect.createBlurEffect(rx, ry, tile)
        else RenderEffect.createBlurEffect(rx, ry, input, tile)
    }

    fun dropShadowEffect(
        dx: Float,
        dy: Float,
        sx: Float,
        sy: Float,
        colorArgb: Int,
        input: RenderEffect?,
        crop: RenderEffect? = null,
    ): RenderEffect {
        val tint = BlendModeColorFilter(colorArgb, AndroidBlendMode.SRC_IN)
        var shadow: RenderEffect = if (input == null) {
            RenderEffect.createColorFilterEffect(tint)
        } else {
            RenderEffect.createColorFilterEffect(tint, input)
        }
        if (sx > 0f || sy > 0f) {
            shadow = blurEffect(sx, sy, AndroidShader.TileMode.DECAL, shadow)
            if (crop != null) shadow = RenderEffect.createBlendModeEffect(crop, shadow, AndroidBlendMode.SRC_IN)
        }
        if (dx != 0f || dy != 0f) {
            shadow = RenderEffect.createOffsetEffect(dx, dy, shadow)
        }
        val foreground = input ?: RenderEffect.createOffsetEffect(0f, 0f)
        return RenderEffect.createBlendModeEffect(shadow, foreground, AndroidBlendMode.SRC_OVER)
    }
}

/**
 * Tier 2 (API 33+): executes arbitrary multi-input AGSL ops (`feComposite arithmetic`, non-procedural
 * `feDisplacementMap`, 32-bit float `linearRGB` compositing/drop-shadow) and per-primitive subregions
 * over GPU-resident `HardwareBuffer` surfaces via a single shared [HardwareRenderer].
 */
@TargetApi(Build.VERSION_CODES.TIRAMISU)
private object AndroidPerPrimitiveGpuExecutor {
    private val srgbColorSpace = AndroidColorSpace.get(AndroidColorSpace.Named.SRGB)
    private const val GPU_BUFFER_USAGE =
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT

    fun canExecute(graph: PlatformSvgFilterGraph): Boolean {
        if (graph.ops.isEmpty() || graph.ops.size > ANDROID_PER_PRIMITIVE_MAX_OPS) return false
        for (op in graph.ops) {
            when (op) {
                is PlatformFilterOp.GaussianBlur -> {
                    if (!op.supportsAndroidBlur()) return false
                    // CLAMP on a full-size texture would extend transparent padding rather than the input subregion.
                    if (op.edgeMode == PlatformFilterEdgeMode.DUPLICATE && !op.region.coversSurface(graph)) return false
                }
                is PlatformFilterOp.DropShadow -> if (!op.supportsAndroidBlur()) return false
                is PlatformFilterOp.Morphology -> if (op.radiusX > ANDROID_MORPHOLOGY_MAX_RADIUS || op.radiusY > ANDROID_MORPHOLOGY_MAX_RADIUS) return false
                is PlatformFilterOp.Merge -> if (op.inputs.isEmpty()) return false
                else -> {}
            }
        }
        return true
    }

    fun applyOffscreen(graph: PlatformSvgFilterGraph, source: Bitmap): Bitmap? {
        return try {
            val fused = sourceShader(graph)
            val output = if (fused != null) {
                renderShaderPass(graph.width, graph.height, graph.ops[graph.outputIndex].region, fused.bind(source.native))
            } else {
                executeGraph(graph, SurfaceSlot(externalBitmap = source.native))
            } ?: return null
            try {
                val copy = output.bitmap?.copy(AndroidBitmap.Config.ARGB_8888, true) ?: return null
                copy.density = source.native.density
                Bitmap(copy)
            } finally {
                output.close()
            }
        } catch (_: RuntimeException) {
            null
        }
    }

    // An integer offset feeding a point sample is just a translated texture lookup. DECAL
    // preserves transparent edges. Never fuse the displaced source itself: that lookup may
    // cross the intermediate crop, unlike the displacement map read at the output pixel.
    private fun sourceShader(graph: PlatformSvgFilterGraph, direct: Boolean = false): SourceShader? {
        fun offset(ref: Int): PlatformFilterOp.Offset? {
            val shift = graph.ops.getOrNull(ref) as? PlatformFilterOp.Offset ?: return null
            return shift.takeIf {
                it.input == PLATFORM_FILTER_SOURCE_GRAPHIC && it.region == graph.sourceRegion &&
                    it.dx == floor(it.dx) && it.dy == floor(it.dy)
            }
        }
        return when (val op = graph.ops[graph.outputIndex]) {
            is PlatformFilterOp.Composite -> {
                if (op.operator != "arithmetic") return null
                val first = if (op.first == PLATFORM_FILTER_SOURCE_GRAPHIC) null else offset(op.first) ?: return null
                val second = if (op.second == PLATFORM_FILTER_SOURCE_GRAPHIC) null else offset(op.second) ?: return null
                SourceShader(AndroidAgslShaders.arithmeticShader(op, direct) ?: return null, first, second, displacement = false)
            }
            is PlatformFilterOp.DisplacementMap -> {
                if (op.input != PLATFORM_FILTER_SOURCE_GRAPHIC) return null
                val map = if (op.map == PLATFORM_FILTER_SOURCE_GRAPHIC) null else offset(op.map) ?: return null
                SourceShader(AndroidAgslShaders.displacementMapShader(op) ?: return null, null, map, displacement = true)
            }
            else -> null
        }
    }

    private class SourceShader(
        private val shader: RuntimeShader,
        private val first: PlatformFilterOp.Offset?,
        private val second: PlatformFilterOp.Offset?,
        private val displacement: Boolean,
    ) {
        fun bind(source: AndroidBitmap): RuntimeShader {
            fun texture(shift: PlatformFilterOp.Offset?, linear: Boolean) =
                AndroidBitmapShader(source, AndroidShader.TileMode.DECAL, AndroidShader.TileMode.DECAL).apply {
                    filterMode = if (linear) AndroidBitmapShader.FILTER_MODE_LINEAR else AndroidBitmapShader.FILTER_MODE_NEAREST
                    if (shift != null) setLocalMatrix(android.graphics.Matrix().apply { setTranslate(shift.dx, shift.dy) })
                }
            val left = texture(first, displacement)
            val right = if (!displacement && first === second) left else texture(second, false)
            if (displacement) {
                // §9.11: in2 supplies channel data from the sRGB source, not destination-space
                // colors. Keep the displaced image color-managed when compositing into the parent.
                shader.setInputShader("src", left)
                shader.setInputBuffer("map", right)
            } else {
                shader.setInputBuffer("first", left)
                shader.setInputBuffer("second", right)
            }
            return shader
        }
    }

    fun drawDirect(
        canvas: Canvas,
        deviceLeft: Int,
        deviceTop: Int,
        deviceWidth: Int,
        deviceHeight: Int,
        userToDevice: Matrix,
        graph: PlatformSvgFilterGraph,
        alpha: Float,
        blend: BlendMode?,
        drawSource: (Canvas, Matrix?) -> Unit,
        clip: Rect?,
    ): Boolean {
        val fused = sourceShader(graph, direct = true) ?: return false
        // Do not return false after drawSource: the common fallback would resolve resources,
        // charge nested effects and collect links a second time. Replay the recording instead.
        val picture = Picture()
        val recording = picture.beginRecording(deviceWidth, deviceHeight)
        try {
            val wrapped = Canvas(recording, deviceWidth, deviceHeight, ownsCanvas = true)
            if (clip != null) wrapped.clipRect(clip)
            wrapped.translate(-deviceLeft.toFloat(), -deviceTop.toFloat())
            wrapped.concat(userToDevice)
            drawSource(wrapped, Matrix().apply { setTranslate(deviceLeft.toFloat(), deviceTop.toFloat()) })
        } finally {
            picture.endRecording()
        }
        val source = try {
            AndroidBitmap.createBitmap(picture)
        } catch (_: RuntimeException) {
            AndroidBitmap.createBitmap(picture, deviceWidth, deviceHeight, AndroidBitmap.Config.ARGB_8888)
        }
        // The immutable source is retained by the parent's shader. No intermediate ImageReader,
        // final sync/readback or detached hardware bitmap copy is needed for this path.
        val paint = AndroidPaint().apply {
            shader = fused.bind(source)
            this.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)
            if (blend != null) blendMode = blend.toAndroidBlendMode()
        }
        val region = graph.ops[graph.outputIndex].region
        val save = canvas.save()
        try {
            canvas.setMatrix(null)
            canvas.translate(deviceLeft.toFloat(), deviceTop.toFloat())
            if (clip != null) canvas.clipRect(clip)
            canvas.native.drawRect(region.left.toFloat(), region.top.toFloat(), region.right.toFloat(), region.bottom.toFloat(), paint)
        } finally {
            canvas.restoreToCount(save)
        }
        return true
    }

    private fun executeGraph(graph: PlatformSvgFilterGraph, sourceGraphic: SurfaceSlot): GpuSurface? {
        val ops = graph.ops
        val width = graph.width
        val height = graph.height
        val fullSurface = Rect(0, 0, width, height)

        // Compute backward liveness so unused branches are skipped and dead GPU buffers close immediately.
        val uses = IntArray(ops.size)
        var usesSourceAlpha = 0
        uses[graph.outputIndex] = 1
        for (i in ops.indices.reversed()) {
            if (uses[i] == 0) continue
            forEachInput(ops[i]) { ref ->
                when {
                    ref >= 0 -> uses[ref]++
                    ref == PLATFORM_FILTER_SOURCE_ALPHA -> usesSourceAlpha++
                }
            }
        }

        val results = arrayOfNulls<GpuSurface>(ops.size)
        var sourceAlphaSurface: GpuSurface? = null

        fun getSourceAlpha(): SurfaceSlot? {
            val existing = sourceAlphaSurface
            if (existing != null) return SurfaceSlot(ownedSurface = existing)
            val created = renderPass(width, height, clipRegion = null) { rec ->
                val paint = AndroidPaint().apply {
                    colorFilter = ColorMatrixColorFilter(androidSourceAlphaMatrix)
                }
                rec.drawBitmap(sourceGraphic.bitmap, 0f, 0f, paint)
            } ?: return null
            sourceAlphaSurface = created
            return SurfaceSlot(ownedSurface = created)
        }

        fun resolveSlot(ref: Int): SurfaceSlot? = when (ref) {
            PLATFORM_FILTER_SOURCE_GRAPHIC -> sourceGraphic
            PLATFORM_FILTER_SOURCE_ALPHA -> getSourceAlpha()
            else -> results[ref]?.let { SurfaceSlot(ownedSurface = it) }
        }

        var complete = false
        try {
            for ((index, op) in ops.withIndex()) {
                if (uses[index] == 0) continue
                val produced: GpuSurface = when (op) {
                    is PlatformFilterOp.Flood -> renderPass(width, height, op.region) { rec ->
                        rec.drawColor(op.colorArgb)
                    } ?: return null

                    is PlatformFilterOp.Offset -> {
                        val inp = resolveSlot(op.input) ?: return null
                        val fractional = op.dx != floor(op.dx) || op.dy != floor(op.dy)
                        renderPass(width, height, op.region) { rec ->
                            val paint = AndroidPaint().apply { isFilterBitmap = fractional }
                            rec.drawBitmap(inp.bitmap, op.dx, op.dy, paint)
                        } ?: return null
                    }

                    is PlatformFilterOp.GaussianBlur -> {
                        val inp = resolveSlot(op.input) ?: return null
                        val tile = if (op.edgeMode == PlatformFilterEdgeMode.DUPLICATE) {
                            AndroidShader.TileMode.CLAMP
                        } else {
                            AndroidShader.TileMode.DECAL
                        }
                        if (op.sigmaX <= 0f && op.sigmaY <= 0f) {
                            renderPass(width, height, op.region) { rec ->
                                rec.drawBitmap(inp.bitmap, 0f, 0f, null)
                            } ?: return null
                        } else {
                            val blurEff = if (op.srgb || graph.isAlphaOnly(op.input)) {
                                AndroidRenderEffectBuilder.blurEffect(op.sigmaX, op.sigmaY, tile, null)
                            } else {
                                val linIn = AndroidAgslShaders.srgbToLinearEffect(null) ?: return null
                                val blurred = AndroidRenderEffectBuilder.blurEffect(op.sigmaX, op.sigmaY, tile, linIn)
                                AndroidAgslShaders.linearToSrgbEffect(blurred) ?: return null
                            }
                            renderEffectPass(width, height, op.region, blurEff) { rec ->
                                rec.drawBitmap(inp.bitmap, 0f, 0f, null)
                            } ?: return null
                        }
                    }

                    is PlatformFilterOp.DropShadow -> {
                        val inp = resolveSlot(op.input) ?: return null
                        if (op.srgb) {
                            val eff = AndroidRenderEffectBuilder.dropShadowEffect(
                                op.dx, op.dy, op.sigmaX, op.sigmaY, op.colorArgb, null,
                                AndroidRenderEffectBuilder.shadowCrop(op, width, height),
                            )
                            renderEffectPass(width, height, op.region, eff) { rec ->
                                rec.drawBitmap(inp.bitmap, 0f, 0f, null)
                            } ?: return null
                        } else {
                            // Exact 32-bit float linearRGB drop-shadow: blur alpha mask, then composite via LINEAR_DROP_SHADOW.
                            var maskEffect: RenderEffect = RenderEffect.createColorFilterEffect(
                                ColorMatrixColorFilter(androidSourceAlphaMatrix),
                            )
                            if (op.sigmaX > 0f || op.sigmaY > 0f) {
                                maskEffect = AndroidRenderEffectBuilder.blurEffect(
                                    op.sigmaX, op.sigmaY, AndroidShader.TileMode.DECAL, maskEffect,
                                )
                                val crop = AndroidRenderEffectBuilder.shadowCrop(op, width, height)
                                if (crop != null) maskEffect = RenderEffect.createBlendModeEffect(crop, maskEffect, AndroidBlendMode.SRC_IN)
                            }
                            if (op.dx != 0f || op.dy != 0f) {
                                maskEffect = RenderEffect.createOffsetEffect(op.dx, op.dy, maskEffect)
                            }
                            val shadowMask = renderEffectPass(width, height, fullSurface, maskEffect) { rec ->
                                rec.drawBitmap(inp.bitmap, 0f, 0f, null)
                            } ?: return null
                            try {
                                val shader = AndroidAgslShaders.linearDropShadowShader(
                                    op.colorArgb, inp.shader(), shadowMask.shader(),
                                ) ?: return null
                                renderShaderPass(width, height, op.region, shader) ?: return null
                            } finally {
                                shadowMask.close()
                            }
                        }
                    }

                    is PlatformFilterOp.ColorMatrix -> {
                        val inp = resolveSlot(op.input) ?: return null
                        if (op.srgb) {
                            renderPass(width, height, op.region) { rec ->
                                val paint = AndroidPaint().apply {
                                    colorFilter = ColorMatrixColorFilter(op.matrix.toAndroidColorMatrix())
                                }
                                rec.drawBitmap(inp.bitmap, 0f, 0f, paint)
                            } ?: return null
                        } else {
                            val shader = AndroidAgslShaders.linearColorMatrixShader(op.matrix, inp.shader()) ?: return null
                            renderShaderPass(width, height, op.region, shader) ?: return null
                        }
                    }

                    is PlatformFilterOp.ComponentTransfer -> {
                        val inp = resolveSlot(op.input) ?: return null
                        if (op.isIdentity) {
                            renderPass(width, height, op.region) { rec ->
                                rec.drawBitmap(inp.bitmap, 0f, 0f, null)
                            } ?: return null
                        } else {
                            val shader = AndroidAgslShaders.componentTransferShader(op, inp.shader()) ?: return null
                            renderShaderPass(width, height, op.region, shader) ?: return null
                        }
                    }

                    is PlatformFilterOp.Blend -> {
                        val first = resolveSlot(op.first) ?: return null
                        val second = resolveSlot(op.second) ?: return null
                        val mode = op.mode.toAndroidBlendMode()
                        if (op.srgb) {
                            renderPass(width, height, op.region) { rec ->
                                rec.drawBitmap(second.bitmap, 0f, 0f, null)
                                val paint = AndroidPaint().apply { blendMode = mode }
                                rec.drawBitmap(first.bitmap, 0f, 0f, paint)
                            } ?: return null
                        } else if (op.mode == BlendMode.SRC_OVER) {
                            val shader = AndroidAgslShaders.linearCompositeShader(0f, first.shader(), second.shader())
                                ?: return null
                            renderShaderPass(width, height, op.region, shader) ?: return null
                        } else {
                            // Blend both linear inputs in one layer, then convert its output back to sRGB.
                            val firstInput = RenderEffect.createBitmapEffect(first.bitmap)
                            val linFirst = AndroidAgslShaders.srgbToLinearEffect(firstInput) ?: return null
                            val linSecond = AndroidAgslShaders.srgbToLinearEffect(null) ?: return null
                            val blended = RenderEffect.createBlendModeEffect(linSecond, linFirst, mode)
                            val effect = AndroidAgslShaders.linearToSrgbEffect(blended) ?: return null
                            renderEffectPass(width, height, op.region, effect) { rec ->
                                rec.drawBitmap(second.bitmap, 0f, 0f, null)
                            } ?: return null
                        }
                    }

                    is PlatformFilterOp.Composite -> {
                        val first = resolveSlot(op.first) ?: return null
                        val second = resolveSlot(op.second) ?: return null
                        if (op.operator == "arithmetic") {
                            val shader = AndroidAgslShaders.arithmeticShader(op) ?: return null
                            shader.setInputShader("first", first.shader())
                            shader.setInputShader("second", second.shader())
                            renderShaderPass(width, height, op.region, shader) ?: return null
                        } else {
                            val linearMode = when (op.operator) {
                                "over" -> 0f
                                "in" -> 1f
                                "out" -> 2f
                                "atop" -> 3f
                                "xor" -> 4f
                                "lighter" -> 5f
                                else -> return null
                            }
                            if (op.srgb) {
                                val mode = when (op.operator) {
                                    "over" -> AndroidBlendMode.SRC_OVER
                                    "in" -> AndroidBlendMode.SRC_IN
                                    "out" -> AndroidBlendMode.SRC_OUT
                                    "atop" -> AndroidBlendMode.SRC_ATOP
                                    "xor" -> AndroidBlendMode.XOR
                                    "lighter" -> AndroidBlendMode.PLUS
                                    else -> return null
                                }
                                renderPass(width, height, op.region) { rec ->
                                    rec.drawBitmap(second.bitmap, 0f, 0f, null)
                                    val paint = AndroidPaint().apply { blendMode = mode }
                                    rec.drawBitmap(first.bitmap, 0f, 0f, paint)
                                } ?: return null
                            } else {
                                val shader = AndroidAgslShaders.linearCompositeShader(linearMode, first.shader(), second.shader())
                                    ?: return null
                                renderShaderPass(width, height, op.region, shader) ?: return null
                            }
                        }
                    }

                    is PlatformFilterOp.Merge -> {
                        if (op.srgb) {
                            val slots = ArrayList<SurfaceSlot>(op.inputs.size)
                            for (ref in op.inputs) slots.add(resolveSlot(ref) ?: return null)
                            renderPass(width, height, op.region) { rec ->
                                for (slot in slots) rec.drawBitmap(slot.bitmap, 0f, 0f, null)
                            } ?: return null
                        } else if (op.inputs.size == 1) {
                            val slot = resolveSlot(op.inputs[0]) ?: return null
                            renderPass(width, height, op.region) { rec ->
                                rec.drawBitmap(slot.bitmap, 0f, 0f, null)
                            } ?: return null
                        } else {
                            var accSlot = resolveSlot(op.inputs[0]) ?: return null
                            var accOwned: GpuSurface? = null
                            try {
                                for (i in 1 until op.inputs.size) {
                                    val topSlot = resolveSlot(op.inputs[i]) ?: return null
                                    val shader = AndroidAgslShaders.linearCompositeShader(0f, topSlot.shader(), accSlot.shader())
                                        ?: return null
                                    val next = renderShaderPass(width, height, op.region, shader) ?: return null
                                    accOwned?.close()
                                    accOwned = next
                                    accSlot = SurfaceSlot(ownedSurface = next)
                                }
                                val finalAcc = accOwned ?: return null
                                accOwned = null
                                finalAcc
                            } finally {
                                accOwned?.close()
                            }
                        }
                    }

                    is PlatformFilterOp.Morphology -> {
                        val inp = resolveSlot(op.input) ?: return null
                        if (op.radiusX <= 0 && op.radiusY <= 0) {
                            renderPass(width, height, op.region) { rec ->
                                rec.drawBitmap(inp.bitmap, 0f, 0f, null)
                            } ?: return null
                        } else if (op.radiusX > 0 && op.radiusY > 0) {
                            val hShader = AndroidAgslShaders.morphology1DShader(
                                stepX = 1f, stepY = 0f, radius = op.radiusX, dilate = op.dilate, srgb = op.srgb,
                                width = width, height = height, inputShader = inp.shader(),
                            ) ?: return null
                            val horiz = renderShaderPass(width, height, fullSurface, hShader) ?: return null
                            try {
                                val vShader = AndroidAgslShaders.morphology1DShader(
                                    stepX = 0f, stepY = 1f, radius = op.radiusY, dilate = op.dilate, srgb = op.srgb,
                                    width = width, height = height, inputShader = horiz.shader(),
                                ) ?: return null
                                renderShaderPass(width, height, op.region, vShader) ?: return null
                            } finally {
                                horiz.close()
                            }
                        } else {
                            val stepX = if (op.radiusX > 0) 1f else 0f
                            val stepY = if (op.radiusY > 0) 1f else 0f
                            val radius = maxOf(op.radiusX, op.radiusY)
                            val shader = AndroidAgslShaders.morphology1DShader(
                                stepX = stepX, stepY = stepY, radius = radius, dilate = op.dilate, srgb = op.srgb,
                                width = width, height = height, inputShader = inp.shader(),
                            ) ?: return null
                            renderShaderPass(width, height, op.region, shader) ?: return null
                        }
                    }

                    is PlatformFilterOp.Turbulence -> {
                        val shader = AndroidAgslShaders.turbulenceShader(op) ?: return null
                        renderShaderPass(width, height, op.region, shader) ?: return null
                    }

                    is PlatformFilterOp.DisplacementMap -> {
                        val inp = resolveSlot(op.input) ?: return null
                        val shader = AndroidAgslShaders.displacementMapShader(op) ?: return null
                        shader.setInputShader("src", inp.shader(linearFilter = true))
                        if (op.flood == null) {
                            val map = resolveSlot(op.map) ?: return null
                            shader.setInputBuffer("map", map.shader(linearFilter = false))
                        }
                        renderShaderPass(width, height, op.region, shader) ?: return null
                    }

                    is PlatformFilterOp.ConvolveMatrix -> {
                        val inp = resolveSlot(op.input) ?: return null
                        val linearFilter = op.dx != floor(op.dx) || op.dy != floor(op.dy)
                        val shader = AndroidAgslShaders.convolveMatrixShader(op, inp.shader(linearFilter)) ?: return null
                        renderShaderPass(width, height, op.region, shader) ?: return null
                    }

                    is PlatformFilterOp.Lighting -> {
                        val inp = resolveSlot(op.input) ?: return null
                        val linearFilter = op.dx != floor(op.dx) || op.dy != floor(op.dy)
                        val shader = AndroidAgslShaders.lightingShader(op, inp.shader(linearFilter)) ?: return null
                        renderShaderPass(width, height, op.region, shader) ?: return null
                    }

                    is PlatformFilterOp.Tile -> {
                        val inp = resolveSlot(op.input) ?: return null
                        val shader = AndroidAgslShaders.tileShader(op, inp.shader()) ?: return null
                        renderShaderPass(width, height, op.region, shader) ?: return null
                    }
                }
                results[index] = produced
                forEachInput(op) { ref ->
                    when {
                        ref >= 0 -> if (--uses[ref] == 0) {
                            results[ref]?.close()
                            results[ref] = null
                        }
                        ref == PLATFORM_FILTER_SOURCE_ALPHA -> if (--usesSourceAlpha == 0) {
                            sourceAlphaSurface?.close()
                            sourceAlphaSurface = null
                        }
                    }
                }
            }
            val finalSurface = results[graph.outputIndex] ?: return null
            results[graph.outputIndex] = null
            complete = true
            return finalSurface
        } finally {
            if (!complete) {
                for (i in results.indices) {
                    results[i]?.close()
                    results[i] = null
                }
            }
            sourceAlphaSurface?.close()
        }
    }

    private inline fun forEachInput(op: PlatformFilterOp, action: (Int) -> Unit) {
        when (op) {
            is PlatformFilterOp.Flood, is PlatformFilterOp.Turbulence -> {}
            is PlatformFilterOp.Offset -> action(op.input)
            is PlatformFilterOp.GaussianBlur -> action(op.input)
            is PlatformFilterOp.DropShadow -> action(op.input)
            is PlatformFilterOp.ColorMatrix -> action(op.input)
            is PlatformFilterOp.ComponentTransfer -> action(op.input)
            is PlatformFilterOp.Morphology -> action(op.input)
            is PlatformFilterOp.ConvolveMatrix -> action(op.input)
            is PlatformFilterOp.Lighting -> action(op.input)
            is PlatformFilterOp.Tile -> action(op.input)
            is PlatformFilterOp.Blend -> {
                action(op.first)
                action(op.second)
            }
            is PlatformFilterOp.Composite -> {
                action(op.first)
                action(op.second)
            }
            is PlatformFilterOp.DisplacementMap -> {
                action(op.input)
                if (op.flood == null) action(op.map)
            }
            is PlatformFilterOp.Merge -> {
                for (ref in op.inputs) action(ref)
            }
        }
    }

    private fun createGpuSurface(width: Int, height: Int): GpuSurface? = try {
        GpuSurface(ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 1, GPU_BUFFER_USAGE))
    } catch (_: RuntimeException) {
        null
    }

    private fun renderPass(
        width: Int,
        height: Int,
        clipRegion: Rect?,
        draw: (RecordingCanvas) -> Unit,
    ): GpuSurface? {
        val surface = createGpuSurface(width, height) ?: return null
        var acquired = false
        try {
            val node = RenderNode("KanvasSvgFilterPass").apply {
                setPosition(0, 0, width, height)
                setClipToBounds(true)
            }
            val recording = node.beginRecording(width, height)
            try {
                if (clipRegion != null) {
                    recording.clipRect(clipRegion.left, clipRegion.top, clipRegion.right, clipRegion.bottom)
                }
                draw(recording)
            } finally {
                node.endRecording()
            }
            if (!SharedOffscreenHardwareRenderer.submit(node, surface.reader)) return null
            if (surface.acquire() == null) return null
            acquired = true
            return surface
        } finally {
            if (!acquired) surface.close()
        }
    }

    private fun renderEffectPass(
        width: Int,
        height: Int,
        outputClip: Rect,
        effect: RenderEffect,
        draw: (RecordingCanvas) -> Unit,
    ): GpuSurface? {
        val effectNode = RenderNode("KanvasSvgFilterEffectPass").apply {
            setPosition(0, 0, width, height)
            setClipToBounds(true)
            setRenderEffect(effect)
        }
        val inner = effectNode.beginRecording(width, height)
        try {
            draw(inner)
        } finally {
            effectNode.endRecording()
        }
        return renderPass(width, height, outputClip) { rec ->
            rec.drawRenderNode(effectNode)
        }
    }

    private fun renderShaderPass(
        width: Int,
        height: Int,
        region: Rect,
        shader: AndroidShader,
    ): GpuSurface? = renderPass(width, height, clipRegion = null) { rec ->
        val paint = AndroidPaint().apply { this.shader = shader }
        rec.drawRect(
            region.left.toFloat(),
            region.top.toFloat(),
            region.right.toFloat(),
            region.bottom.toFloat(),
            paint,
        )
    }

    private class GpuSurface(val reader: ImageReader) {
        var image: Image? = null
        var hardwareBuffer: HardwareBuffer? = null
        var bitmap: AndroidBitmap? = null
        private var nearestShader: AndroidBitmapShader? = null
        private var linearShader: AndroidBitmapShader? = null

        fun acquire(): AndroidBitmap? {
            val img = reader.acquireNextImage() ?: return null
            image = img
            val hb = img.hardwareBuffer ?: return null
            hardwareBuffer = hb
            val bmp = AndroidBitmap.wrapHardwareBuffer(hb, srgbColorSpace) ?: return null
            bitmap = bmp
            return bmp
        }

        fun shader(linearFilter: Boolean = false): AndroidBitmapShader {
            val bmp = checkNotNull(bitmap)
            return if (linearFilter) {
                linearShader ?: AndroidBitmapShader(bmp, AndroidShader.TileMode.DECAL, AndroidShader.TileMode.DECAL).apply {
                    filterMode = AndroidBitmapShader.FILTER_MODE_LINEAR
                }.also { linearShader = it }
            } else {
                nearestShader ?: AndroidBitmapShader(bmp, AndroidShader.TileMode.DECAL, AndroidShader.TileMode.DECAL).apply {
                    filterMode = AndroidBitmapShader.FILTER_MODE_NEAREST
                }.also { nearestShader = it }
            }
        }

        fun close() {
            nearestShader = null
            linearShader = null
            bitmap?.recycle()
            bitmap = null
            hardwareBuffer?.close()
            hardwareBuffer = null
            image?.close()
            image = null
            reader.close()
        }
    }

    private class SurfaceSlot(
        val ownedSurface: GpuSurface? = null,
        private val externalBitmap: AndroidBitmap? = null,
    ) {
        private var externalNearest: AndroidBitmapShader? = null
        private var externalLinear: AndroidBitmapShader? = null

        val bitmap: AndroidBitmap get() = ownedSurface?.bitmap ?: checkNotNull(externalBitmap)

        fun shader(linearFilter: Boolean = false): AndroidBitmapShader {
            if (ownedSurface != null) return ownedSurface.shader(linearFilter)
            val bmp = checkNotNull(externalBitmap)
            return if (linearFilter) {
                externalLinear ?: AndroidBitmapShader(bmp, AndroidShader.TileMode.DECAL, AndroidShader.TileMode.DECAL).apply {
                    filterMode = AndroidBitmapShader.FILTER_MODE_LINEAR
                }.also { externalLinear = it }
            } else {
                externalNearest ?: AndroidBitmapShader(bmp, AndroidShader.TileMode.DECAL, AndroidShader.TileMode.DECAL).apply {
                    filterMode = AndroidBitmapShader.FILTER_MODE_NEAREST
                }.also { externalNearest = it }
            }
        }
    }
}

@TargetApi(Build.VERSION_CODES.TIRAMISU)
private object AndroidAgslShaders {
    // Zero-uniform color-space transfer RenderEffects are deeply immutable and shared across all filters.
    private val cachedSrgbToLinearEffect: RenderEffect? by lazy {
        try {
            RenderEffect.createRuntimeShaderEffect(RuntimeShader(SvgFilterShaders.SRGB_TO_LINEAR), "src")
        } catch (_: Throwable) {
            null
        }
    }
    private val cachedLinearToSrgbEffect: RenderEffect? by lazy {
        try {
            RenderEffect.createRuntimeShaderEffect(RuntimeShader(SvgFilterShaders.LINEAR_TO_SRGB), "src")
        } catch (_: Throwable) {
            null
        }
    }

    // Reusable compiled RuntimeShader templates for RenderEffect creation (createRuntimeShaderEffect snapshots uniforms).
    private val shaderLock = Any()
    private val reusableLinearColorMatrix: RuntimeShader? by lazy { compileAgsl(SvgFilterShaders.LINEAR_COLOR_MATRIX) }
    private val reusableConvolveMatrix: RuntimeShader? by lazy { compileAgsl(SvgFilterShaders.CONVOLVE_MATRIX) }
    private val reusableLighting: RuntimeShader? by lazy { compileAgsl(SvgFilterShaders.LIGHTING) }
    private val reusableTile: RuntimeShader? by lazy { compileAgsl(SvgFilterShaders.TILE) }
    private val reusableMorphology: RuntimeShader? by lazy { compileAgsl(SvgFilterShaders.MORPHOLOGY_1D) }

    private fun compileAgsl(source: String): RuntimeShader? = try {
        RuntimeShader(source)
    } catch (_: Throwable) {
        null
    }

    // Filter Effects §§9.8, 10: the two source textures are premultiplied sRGB data.
    // Only the finished, unpremultiplied result is converted into the target color space.
    private const val DIRECT_ARITHMETIC = """
        uniform shader first;
        uniform shader second;
        uniform float4 k;
        uniform float linearSpace;
        ${SvgFilterShaders.COLOR_SPACE_HELPERS}
        half4 main(float2 coord) {
            float4 p = float4(first.eval(coord));
            float4 q = float4(second.eval(coord));
            if (linearSpace > 0.5) {
                p = toLinearPremul(p);
                q = toLinearPremul(q);
            }
            float4 r = clamp(k.x * p * q + k.y * p + k.z * q + float4(k.w), 0.0, 1.0);
            if (r.a <= 0.0) return half4(0.0);
            float3 rgb = clamp(r.rgb / r.a, 0.0, 1.0);
            if (linearSpace < 0.5) {
                rgb = float3(srgbToLinear(rgb.r), srgbToLinear(rgb.g), srgbToLinear(rgb.b));
            }
            return half4(float3(fromLinearSrgb(half3(rgb))) * r.a, r.a);
        }
    """

    fun verifyAllCompile(): List<String> {
        val all = listOf(
            "SRGB_TO_LINEAR" to SvgFilterShaders.SRGB_TO_LINEAR,
            "LINEAR_TO_SRGB" to SvgFilterShaders.LINEAR_TO_SRGB,
            "LINEAR_COLOR_MATRIX" to SvgFilterShaders.LINEAR_COLOR_MATRIX,
            "SRGB_ARITHMETIC" to SvgFilterShaders.SRGB_ARITHMETIC,
            "DIRECT_ARITHMETIC" to DIRECT_ARITHMETIC,
            "LINEAR_ARITHMETIC" to SvgFilterShaders.LINEAR_ARITHMETIC,
            "LINEAR_COMPOSITE" to SvgFilterShaders.LINEAR_COMPOSITE,
            "LINEAR_DROP_SHADOW" to SvgFilterShaders.LINEAR_DROP_SHADOW,
            "COMPONENT_TRANSFER_LUT" to SvgFilterShaders.COMPONENT_TRANSFER_LUT,
            "TURBULENCE" to SvgFilterShaders.TURBULENCE,
            "DISPLACEMENT_MAP" to SvgFilterShaders.DISPLACEMENT_MAP,
            "DISPLACEMENT_FLOOD" to SvgFilterShaders.DISPLACEMENT_FLOOD,
            "CONVOLVE_MATRIX" to SvgFilterShaders.CONVOLVE_MATRIX,
            "LIGHTING" to SvgFilterShaders.LIGHTING,
            "TILE" to SvgFilterShaders.TILE,
            "MORPHOLOGY_1D" to SvgFilterShaders.MORPHOLOGY_1D,
        )
        val errors = ArrayList<String>()
        for ((name, source) in all) {
            try {
                RuntimeShader(source)
            } catch (error: Throwable) {
                errors.add("$name: ${error.message}")
            }
        }
        return errors
    }

    private fun makeLutShader(pixels: IntArray, width: Int, height: Int): AndroidBitmapShader {
        val bmp = AndroidBitmap.createBitmap(pixels, width, height, AndroidBitmap.Config.ARGB_8888)
        return AndroidBitmapShader(bmp, AndroidShader.TileMode.CLAMP, AndroidShader.TileMode.CLAMP).apply {
            filterMode = AndroidBitmapShader.FILTER_MODE_NEAREST
        }
    }

    private fun chain(shader: RuntimeShader, input: RenderEffect?, uniformName: String = "src"): RenderEffect {
        val effect = RenderEffect.createRuntimeShaderEffect(shader, uniformName)
        return if (input == null) effect else RenderEffect.createChainEffect(effect, input)
    }

    fun srgbToLinearEffect(input: RenderEffect?): RenderEffect? {
        val effect = cachedSrgbToLinearEffect ?: return null
        return if (input == null) effect else RenderEffect.createChainEffect(effect, input)
    }

    fun linearToSrgbEffect(input: RenderEffect): RenderEffect? {
        val effect = cachedLinearToSrgbEffect ?: return null
        return RenderEffect.createChainEffect(effect, input)
    }

    fun linearColorMatrixShader(matrix: FloatArray, input: AndroidShader): RuntimeShader? = try {
        buildLinearColorMatrixShader(RuntimeShader(SvgFilterShaders.LINEAR_COLOR_MATRIX), matrix)
            .apply { setInputShader("src", input) }
    } catch (_: Throwable) {
        null
    }

    fun linearColorMatrixEffect(matrix: FloatArray, input: RenderEffect?): RenderEffect? = try {
        val template = reusableLinearColorMatrix ?: return null
        synchronized(shaderLock) {
            chain(buildLinearColorMatrixShader(template, matrix), input)
        }
    } catch (_: Throwable) {
        null
    }

    private fun buildLinearColorMatrixShader(shader: RuntimeShader, matrix: FloatArray): RuntimeShader =
        shader.apply {
            setFloatUniform("row0", matrix[0], matrix[1], matrix[2], matrix[3])
            setFloatUniform("row1", matrix[5], matrix[6], matrix[7], matrix[8])
            setFloatUniform("row2", matrix[10], matrix[11], matrix[12], matrix[13])
            setFloatUniform("row3", matrix[15], matrix[16], matrix[17], matrix[18])
            setFloatUniform("bias", matrix[4], matrix[9], matrix[14], matrix[19])
        }

    fun arithmeticShader(op: PlatformFilterOp.Composite, direct: Boolean = false): RuntimeShader? {
        val source = when {
            direct -> DIRECT_ARITHMETIC
            op.srgb -> SvgFilterShaders.SRGB_ARITHMETIC
            else -> SvgFilterShaders.LINEAR_ARITHMETIC
        }
        return compileAgsl(source)?.apply {
            setFloatUniform("k", op.k1, op.k2, op.k3, op.k4)
            if (direct) setFloatUniform("linearSpace", if (op.srgb) 0f else 1f)
        }
    }

    fun arithmeticEffectWithFixedSecond(
        op: PlatformFilterOp.Composite,
        secondShader: AndroidShader,
        firstInput: RenderEffect?,
    ): RenderEffect? = try {
        val shader = arithmeticShader(op) ?: return null
        shader.setInputShader("second", secondShader)
        chain(shader, firstInput, uniformName = "first")
    } catch (_: Throwable) {
        null
    }

    fun arithmeticEffectWithFixedFirst(
        op: PlatformFilterOp.Composite,
        firstShader: AndroidShader,
        secondInput: RenderEffect?,
    ): RenderEffect? = try {
        val shader = arithmeticShader(op) ?: return null
        shader.setInputShader("first", firstShader)
        chain(shader, secondInput, uniformName = "second")
    } catch (_: Throwable) {
        null
    }

    fun linearCompositeShader(mode: Float, first: AndroidShader, second: AndroidShader): RuntimeShader? = try {
        RuntimeShader(SvgFilterShaders.LINEAR_COMPOSITE).apply {
            setInputShader("first", first)
            setInputShader("second", second)
            setFloatUniform("mode", mode)
        }
    } catch (_: Throwable) {
        null
    }

    fun linearDropShadowShader(
        colorArgb: Int,
        input: AndroidShader,
        shadowMask: AndroidShader,
    ): RuntimeShader? = try {
        val fa = Color.alpha(colorArgb) / 255.0
        val fr = svgSrgbToLinearChannel(Color.red(colorArgb) / 255.0) * fa
        val fg = svgSrgbToLinearChannel(Color.green(colorArgb) / 255.0) * fa
        val fb = svgSrgbToLinearChannel(Color.blue(colorArgb) / 255.0) * fa
        RuntimeShader(SvgFilterShaders.LINEAR_DROP_SHADOW).apply {
            setInputShader("src", input)
            setInputShader("shadowMask", shadowMask)
            setFloatUniform("floodLinear", fr.toFloat(), fg.toFloat(), fb.toFloat(), fa.toFloat())
        }
    } catch (_: Throwable) {
        null
    }

    fun componentTransferShader(op: PlatformFilterOp.ComponentTransfer, input: AndroidShader): RuntimeShader? = try {
        buildComponentTransferShader(RuntimeShader(SvgFilterShaders.COMPONENT_TRANSFER_LUT), op)
            .apply { setInputShader("src", input) }
    } catch (_: Throwable) {
        null
    }

    fun componentTransferEffect(op: PlatformFilterOp.ComponentTransfer, input: RenderEffect?): RenderEffect? = try {
        // Use a fresh RuntimeShader per call so the LUT BitmapShader/Bitmap is not retained by a global singleton.
        chain(buildComponentTransferShader(RuntimeShader(SvgFilterShaders.COMPONENT_TRANSFER_LUT), op), input)
    } catch (_: Throwable) {
        null
    }

    private fun buildComponentTransferShader(shader: RuntimeShader, op: PlatformFilterOp.ComponentTransfer): RuntimeShader {
        val lutPixels = buildComponentTransferLutPixels(op)
        return shader.apply {
            setInputBuffer("lut", makeLutShader(lutPixels, PLATFORM_TRANSFER_LUT_SIZE, 4))
        }
    }

    fun turbulenceShader(op: PlatformFilterOp.Turbulence): RuntimeShader? = try {
        val lutPixels = buildSvgNoiseLutPixels(op.seed)
        RuntimeShader(SvgFilterShaders.TURBULENCE).apply {
            setInputBuffer("lut", makeLutShader(lutPixels, 256, 9))
            setFloatUniform("coordOffset", 0f, 0f)
            setFloatUniform("coordScale", 1f, 1f)
            setFloatUniform("noiseScale", op.scaleX, op.scaleY)
            setFloatUniform("origin", op.originX, op.originY)
            setFloatUniform("period", op.periodX.toFloat(), op.periodY.toFloat())
            setFloatUniform("wrap", op.wrapX.toFloat(), op.wrapY.toFloat())
            setFloatUniform(
                "flags",
                op.octaves.toFloat(),
                if (op.fractal) 1f else 0f,
                if (op.srgb) 0f else 1f,
                0f,
            )
        }
    } catch (_: Throwable) {
        null
    }

    fun displacementMapShader(op: PlatformFilterOp.DisplacementMap): RuntimeShader? {
        val flood = op.flood
        val source = if (flood == null) SvgFilterShaders.DISPLACEMENT_MAP else SvgFilterShaders.DISPLACEMENT_FLOOD
        return compileAgsl(source)?.apply {
            setFloatUniform("dispScale", op.scaleX, op.scaleY)
            if (flood == null) {
                setFloatUniform("flags", op.xChannel.toFloat(), op.yChannel.toFloat(), if (op.srgb) 0f else 1f, 0f)
            } else {
                val bounds = flood.region
                setFloatUniform("mapBounds", bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat())
                setFloatUniform("channels", flood.color.channel(op.xChannel, op.srgb).toFloat(), flood.color.channel(op.yChannel, op.srgb).toFloat())
            }
        }
    }

    fun displacementMapEffect(
        op: PlatformFilterOp.DisplacementMap,
        mapShader: AndroidShader,
        input: RenderEffect?,
    ): RenderEffect? = try {
        val shader = displacementMapShader(op) ?: return null
        if (op.flood == null) shader.setInputShader("map", mapShader)
        chain(shader, input)
    } catch (_: Throwable) {
        null
    }

    fun convolveMatrixShader(op: PlatformFilterOp.ConvolveMatrix, input: AndroidShader): RuntimeShader? = try {
        buildConvolveMatrixShader(RuntimeShader(SvgFilterShaders.CONVOLVE_MATRIX), op)
            .apply { setInputShader("src", input) }
    } catch (_: Throwable) {
        null
    }

    fun convolveMatrixEffect(op: PlatformFilterOp.ConvolveMatrix, input: RenderEffect?): RenderEffect? = try {
        val template = reusableConvolveMatrix ?: return null
        synchronized(shaderLock) {
            chain(buildConvolveMatrixShader(template, op), input)
        }
    } catch (_: Throwable) {
        null
    }

    private fun buildConvolveMatrixShader(shader: RuntimeShader, op: PlatformFilterOp.ConvolveMatrix): RuntimeShader {
        val edgeIdx = when (op.edgeMode) {
            PlatformFilterEdgeMode.NONE -> 0f
            PlatformFilterEdgeMode.DUPLICATE -> 1f
            PlatformFilterEdgeMode.WRAP -> 2f
        }
        val w = op.weights
        return shader.apply {
            setFloatUniform(
                "bounds",
                op.inputBounds.left.toFloat(),
                op.inputBounds.top.toFloat(),
                op.inputBounds.right.toFloat(),
                op.inputBounds.bottom.toFloat(),
            )
            setFloatUniform("params", op.orderX.toFloat(), op.orderY.toFloat(), op.targetX.toFloat(), op.targetY.toFloat())
            setFloatUniform("stepAndEdge", op.dx, op.dy, edgeIdx, op.bias)
            setFloatUniform("flags", if (op.preserveAlpha) 1f else 0f, if (op.srgb) 0f else 1f, 1f, 1f)
            setFloatUniform("row0", w[0], w[1], w[2], w[3])
            setFloatUniform("row1", w[5], w[6], w[7], w[8])
            setFloatUniform("row2", w[10], w[11], w[12], w[13])
            setFloatUniform("row3", w[15], w[16], w[17], w[18])
            setFloatUniform("row4", w[20], w[21], w[22], w[23])
            setFloatUniform("col4", w[4], w[9], w[14], w[19])
            setFloatUniform("w44", w[24])
        }
    }

    fun lightingShader(op: PlatformFilterOp.Lighting, input: AndroidShader): RuntimeShader? = try {
        buildLightingShader(RuntimeShader(SvgFilterShaders.LIGHTING), op)
            .apply { setInputShader("src", input) }
    } catch (_: Throwable) {
        null
    }

    fun lightingEffect(op: PlatformFilterOp.Lighting, input: RenderEffect?): RenderEffect? = try {
        val template = reusableLighting ?: return null
        synchronized(shaderLock) {
            chain(buildLightingShader(template, op), input)
        }
    } catch (_: Throwable) {
        null
    }

    private fun buildLightingShader(shader: RuntimeShader, op: PlatformFilterOp.Lighting): RuntimeShader =
        shader.apply {
            setFloatUniform(
                "boundsPx",
                op.inputBounds.left.toFloat(),
                op.inputBounds.top.toFloat(),
                op.inputBounds.right.toFloat(),
                op.inputBounds.bottom.toFloat(),
            )
            setFloatUniform("coordOffset", 0f, 0f)
            setFloatUniform("coordScale", 1f, 1f)
            setFloatUniform("invCoordScale", 1f, 1f)
            setFloatUniform(
                "modeParams",
                if (op.specular) 1f else 0f,
                op.lightType.toFloat(),
                if (op.srgb) 0f else 1f,
                op.surfaceScale,
            )
            setFloatUniform("lightParams", op.intensity, op.exponent, op.spotCutoff, op.spotExponent)
            setFloatUniform("lightColor", op.lightColorR, op.lightColorG, op.lightColorB, 1f)
            setFloatUniform("stepAndSurf", op.dx, op.dy, op.surfaceScaleX, op.surfaceScaleY)
            setFloatUniform("originAndUnused", op.originX, op.originY, 0f, 0f)
            setFloatUniform("lightPos", op.lightX, op.lightY, op.lightZ, 0f)
            setFloatUniform("spotAxis", op.axisX, op.axisY, op.axisZ, 0f)
        }

    fun tileShader(op: PlatformFilterOp.Tile, input: AndroidShader): RuntimeShader? = try {
        buildTileShader(RuntimeShader(SvgFilterShaders.TILE), op)
            .apply { setInputShader("src", input) }
    } catch (_: Throwable) {
        null
    }

    fun tileEffect(op: PlatformFilterOp.Tile, input: RenderEffect?): RenderEffect? = try {
        val template = reusableTile ?: return null
        synchronized(shaderLock) {
            chain(buildTileShader(template, op), input)
        }
    } catch (_: Throwable) {
        null
    }

    private fun buildTileShader(shader: RuntimeShader, op: PlatformFilterOp.Tile): RuntimeShader =
        shader.apply {
            setFloatUniform(
                "tileRect",
                op.tileRect.left.toFloat(),
                op.tileRect.top.toFloat(),
                (op.tileRect.right - op.tileRect.left).toFloat(),
                (op.tileRect.bottom - op.tileRect.top).toFloat(),
            )
        }

    fun morphology1DShader(
        stepX: Float,
        stepY: Float,
        radius: Int,
        dilate: Boolean,
        srgb: Boolean,
        width: Int,
        height: Int,
        inputShader: AndroidShader,
    ): RuntimeShader? = try {
        RuntimeShader(SvgFilterShaders.MORPHOLOGY_1D).apply {
            setInputShader("src", inputShader)
            setFloatUniform("linearSpace", if (srgb) 0f else 1f)
            setFloatUniform("bounds", 0f, 0f, width.toFloat(), height.toFloat())
            setFloatUniform("params", stepX, stepY, radius.toFloat(), if (dilate) 1f else 0f)
        }
    } catch (_: Throwable) {
        null
    }

    fun morphologyEffect(
        op: PlatformFilterOp.Morphology,
        bounds: Rect,
        input: RenderEffect?,
    ): RenderEffect? = try {
        val template = reusableMorphology ?: return null
        val dilateFlag = if (op.dilate) 1f else 0f
        synchronized(shaderLock) {
            template.setFloatUniform("linearSpace", if (op.srgb) 0f else 1f)
            template.setFloatUniform("bounds", bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat())
            var current = input
            if (op.radiusX > 0) {
                template.setFloatUniform("params", 1f, 0f, op.radiusX.toFloat(), dilateFlag)
                current = chain(template, current)
            }
            if (op.radiusY > 0) {
                template.setFloatUniform("params", 0f, 1f, op.radiusY.toFloat(), dilateFlag)
                current = chain(template, current)
            }
            current
        }
    } catch (_: Throwable) {
        null
    }
}
