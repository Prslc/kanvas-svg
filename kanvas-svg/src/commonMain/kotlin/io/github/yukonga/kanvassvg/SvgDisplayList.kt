package io.github.yukonga.kanvassvg

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.ColorFilter
import io.github.yukonga.kanvassvg.graphics.Canvas
import io.github.yukonga.kanvassvg.graphics.Matrix
import io.github.yukonga.kanvassvg.graphics.svgDeviceMatrix
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.hypot

private const val MAX_DISPLAY_LIST_CACHE_ENTRIES = 4

internal fun ComposeCanvas.svgDeviceScale(): Size {
    val axes = floatArrayOf(1f, 0f, 0f, 1f)
    svgDeviceMatrix().mapVectors(axes)
    return Size(hypot(axes[0], axes[1]), hypot(axes[2], axes[3]))
}

internal expect class SvgDisplayList {
    val width: Float
    val height: Float
    fun isValid(): Boolean
    fun replay(composeCanvas: ComposeCanvas, targetWidth: Float, targetHeight: Float): Boolean
    fun dispose()
}

/**
 * Records SVG vector/filter drawing commands into a reusable platform display list
 * (Skia `Picture` on Skiko, `RenderNode` on Android hardware canvases).
 * Returns `null` if the target canvas does not support display-list recording (e.g. Android software canvas).
 */
internal expect fun recordSvgDisplayList(
    composeCanvas: ComposeCanvas,
    recordWidth: Float,
    recordHeight: Float,
    draw: (Canvas) -> Unit,
): SvgDisplayList?

internal expect fun withSvgPainterLayer(
    composeCanvas: ComposeCanvas,
    width: Float,
    height: Float,
    alpha: Float,
    colorFilter: ColorFilter?,
    draw: () -> Unit,
)

/** A frame may borrow only time-independent, non-interactive content from the same document and viewport. */
internal class SvgStaticFrame(
    val canvas: ComposeCanvas, val cache: SvgDisplayListCache, options: SvgRenderOptions, val width: Float, val height: Float,
) {
    private val presentation = options.newBuilder().apply {
        sampleTimeMillis = 0L
        interactionState = null
    }.build()

    fun key(first: SvgNode, transform: RecordedTransform) =
        DisplayListCacheKey(presentation, width.toBits(), height.toBits(), first, transform)
}

// A recorded run includes the live root CTM. Even a constant transform-origin can
// move when the root's fill-box or stroke-box changes with animated descendants.
internal class RecordedTransform(matrix: Matrix) {
    private val values = FloatArray(9).also(matrix::getValues)
    override fun equals(other: Any?): Boolean = other is RecordedTransform && values.contentEquals(other.values)
    override fun hashCode(): Int = values.contentHashCode()
}

internal data class DisplayListCacheKey(
    val options: SvgRenderOptions,
    val targetWidthBits: Int,
    val targetHeightBits: Int,
    val firstChild: SvgNode? = null,
    val transform: RecordedTransform? = null,
)

@OptIn(ExperimentalAtomicApi::class)
internal class CachedDisplayList(
    val key: DisplayListCacheKey,
    val displayList: SvgDisplayList,
    val linkRegions: List<SvgLinkRegion>,
    val nextChild: Int = 0,
    val work: Int = 0,
    val layerPixels: Long = 0,
    val rasterScale: Size? = null,
) {
    // Starts at 1 for cache ownership; borrows increment while replaying so eviction never causes use-after-free.
    private val refCount = AtomicInt(1)

    fun tryAcquire(): Boolean {
        while (true) {
            val current = refCount.load()
            if (current <= 0) return false
            if (refCount.compareAndSet(current, current + 1)) return true
        }
    }

    fun release() {
        if (refCount.addAndFetch(-1) == 0) {
            displayList.dispose()
        }
    }
}

/**
 * Small bounded, lock-free reference-counted cache of recorded [SvgDisplayList] entries owned by a [ParsedSvgDocument].
 */
@OptIn(ExperimentalAtomicApi::class)
internal class SvgDisplayListCache {
    private val entries = AtomicReference<List<CachedDisplayList>>(emptyList())

    private val hits = AtomicInt(0)
    internal val hitCount: Int get() = hits.load()

    fun tryReplay(
        key: DisplayListCacheKey,
        composeCanvas: ComposeCanvas,
        targetWidth: Float,
        targetHeight: Float,
        remainingWork: Int = Int.MAX_VALUE,
        remainingPixels: Long = Long.MAX_VALUE,
    ): CachedDisplayList? {
        val match = entries.load().firstOrNull { it.key == key } ?: return null
        // Vector recordings remain reusable under arbitrary host transforms. An embedded
        // root bitmap, however, was sampled at the resolution of the original canvas.
        if (match.rasterScale != null && match.rasterScale != composeCanvas.svgDeviceScale()) return null
        require(match.work <= remainingWork) { "SVG expansion exceeds limits" }
        require(match.layerPixels <= remainingPixels) { "SVG intermediate bitmap budget exceeded" }
        if (!match.tryAcquire()) return null
        try {
            if (!match.displayList.isValid()) {
                evict(match)
                return null
            }
            // An Android software canvas cannot replay a valid RenderNode. Keep it for the next hardware frame.
            if (!match.displayList.replay(composeCanvas, targetWidth, targetHeight)) return null
            if (hits.addAndFetch(1) < 0) hits.store(0)
            return match
        } finally {
            match.release()
        }
    }

    fun put(entry: CachedDisplayList) {
        while (true) {
            val current = entries.load()
            val evicted = ArrayList<CachedDisplayList>(2)
            val next = ArrayList<CachedDisplayList>(MAX_DISPLAY_LIST_CACHE_ENTRIES)
            next.add(entry)
            for (existing in current) {
                if (existing.key == entry.key || !existing.displayList.isValid()) {
                    evicted.add(existing)
                } else if (next.size < MAX_DISPLAY_LIST_CACHE_ENTRIES) {
                    next.add(existing)
                } else {
                    evicted.add(existing)
                }
            }
            if (entries.compareAndSet(current, next)) {
                for (old in evicted) old.release()
                return
            }
        }
    }

    private fun evict(target: CachedDisplayList) {
        while (true) {
            val current = entries.load()
            if (target !in current) return
            val next = current.filter { it !== target }
            if (entries.compareAndSet(current, next)) {
                target.release()
                return
            }
        }
    }

    fun clear() {
        val old = entries.exchange(emptyList())
        for (entry in old) entry.release()
    }
}
