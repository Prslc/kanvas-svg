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
private val EmptyLinkResult = SvgResult.Success(emptyList<SvgLinkRegion>())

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
    /** The live root already installed the exact output clip, including fractional edges. */
    fun replayInViewport(canvas: Canvas): Boolean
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
    val canvas: ComposeCanvas, val cache: SvgDisplayListCache, private val options: SvgRenderOptions, val width: Float, val height: Float,
) {
    private var presentation: SvgRenderOptions? = null

    fun matches(key: DisplayListCacheKey, first: SvgNode, transform: RecordedTransform?): Boolean {
        if (key.firstChild !== first || key.targetWidthBits != width.toBits() || key.targetHeightBits != height.toBits() ||
            key.transform != transform
        ) return false
        presentation?.let { return it == key.options }
        if (!options.samePresentation(key.options)) return false
        presentation = key.options
        return true
    }

    // Normalize and snapshot the CSS variables only when storing a new presentation.
    fun key(first: SvgNode, transform: RecordedTransform?): DisplayListCacheKey {
        val normalized = presentation ?: options.newBuilder().apply {
            sampleTimeMillis = 0L
            interactionState = null
        }.build().also { presentation = it }
        return DisplayListCacheKey(normalized, width.toBits(), height.toBits(), first, transform)
    }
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
    linkRegions: List<SvgLinkRegion>,
    val nextChild: Int = 0,
    val work: Int = 0,
    val layerPixels: Long = 0,
    val rasterScale: Size? = null,
) {
    val result = if (linkRegions.isEmpty()) EmptyLinkResult else SvgResult.Success(linkRegions)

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

    private inline fun find(matches: (DisplayListCacheKey) -> Boolean): CachedDisplayList? {
        val snapshot = entries.load()
        for (i in snapshot.indices) {
            val entry = snapshot[i]
            if (matches(entry.key)) return entry
        }
        return null
    }

    // Compare the whole-document key in place. Static child runs can have exactly the
    // same presentation and dimensions as a document sampled at time zero.
    fun tryReplayDocument(
        options: SvgRenderOptions,
        composeCanvas: ComposeCanvas,
        targetWidth: Float,
        targetHeight: Float,
    ): SvgResult.Success<List<SvgLinkRegion>>? {
        val widthBits = targetWidth.toBits()
        val heightBits = targetHeight.toBits()
        val match = find { key ->
            key.firstChild == null && key.transform == null && key.targetWidthBits == widthBits &&
                key.targetHeightBits == heightBits && key.options == options
        } ?: return null
        // Vector recordings remain reusable under arbitrary host transforms. An embedded
        // root bitmap, however, was sampled at the resolution of the original canvas.
        if (match.rasterScale != null && match.rasterScale != composeCanvas.svgDeviceScale()) return null
        return replay(match) { it.replay(composeCanvas, targetWidth, targetHeight) }?.result
    }

    inline fun tryReplayRun(
        frame: SvgStaticFrame,
        first: SvgNode,
        transform: RecordedTransform?,
        remainingWork: Int,
        remainingPixels: Long,
        draw: (SvgDisplayList) -> Boolean,
    ): CachedDisplayList? {
        val match = find { frame.matches(it, first, transform) } ?: return null
        require(match.work <= remainingWork) { "SVG expansion exceeds limits" }
        require(match.layerPixels <= remainingPixels) { "SVG intermediate bitmap budget exceeded" }
        return replay(match, draw)
    }

    private inline fun replay(match: CachedDisplayList, draw: (SvgDisplayList) -> Boolean): CachedDisplayList? {
        return match.borrow { list ->
            // Both backends validate before drawing. Only a failure needs distinguishing
            // a discarded recording from a valid RenderNode on a software canvas.
            if (!draw(list)) {
                if (!list.isValid()) evict(match)
                return null
            }
            if (hits.addAndFetch(1) < 0) hits.store(0)
            match
        }
    }

    // A snapshot can be superseded before either a replay or a validity probe.
    private inline fun <T> CachedDisplayList.borrow(block: (SvgDisplayList) -> T): T? {
        if (!tryAcquire()) return null
        try {
            return block(displayList)
        } finally {
            release()
        }
    }

    fun put(entry: CachedDisplayList) {
        while (true) {
            val current = entries.load()
            val next = ArrayList<CachedDisplayList>(MAX_DISPLAY_LIST_CACHE_ENTRIES)
            next.add(entry)
            for (i in current.indices) {
                if (next.size == MAX_DISPLAY_LIST_CACHE_ENTRIES) break
                val existing = current[i]
                if (existing.key != entry.key && existing.borrow { it.isValid() } == true) next.add(existing)
            }
            if (entries.compareAndSet(current, next)) {
                for (i in current.indices) {
                    val old = current[i]
                    if (old !in next) old.release()
                }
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
