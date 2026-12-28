package io.github.yukonga.kanvassvg

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Drives the declarative timeline and pointer interaction of one [ParsedSvgDocument].
 *
 * The controller is a plain state machine with explicit time input: call [advance] once per frame with a monotonic
 * frame time, forward pointer input in CSS layout coordinates, and render with [renderOptions]. It keeps
 * two clocks: the document timeline (SMIL and CSS animations, controlled by [play], [pause], [seekTo], and [speed])
 * and an interaction clock that always advances, so CSS transitions finish while the timeline is paused.
 *
 * Public timeline properties ([currentTimeMillis], [isPlaying], [speed], [loop], [revision]) are backed by
 * Compose snapshot state so UI controls and [AnimatedSvgPainter] observe updates without polling.
 *
 * Not thread-safe; use it from one thread, such as the Compose UI thread.
 */
@Stable
public class SvgAnimationController(
    public val document: ParsedSvgDocument,
    autoPlay: Boolean = true,
) {
    /** Current document timeline position in milliseconds. */
    public var currentTimeMillis: Long by mutableLongStateOf(0L)
        private set

    /** True while [advance] moves the document timeline forward. */
    public var isPlaying: Boolean by mutableStateOf(autoPlay)
        private set

    private var speedState: Float by mutableFloatStateOf(1f)

    /** Timeline speed multiplier. Zero freezes the timeline without pausing; must be finite and non-negative. */
    public var speed: Float
        get() = speedState
        set(value) {
            require(value.isFinite() && value >= 0f) { "speed must be finite and non-negative: $value" }
            if (speedState != value) {
                speedState = value
                changed(stateChanged = false)
            }
        }

    private var loopState: Boolean by mutableStateOf(false)

    /** Restarts a finite timeline from zero after it reaches [document]'s end. */
    public var loop: Boolean
        get() = loopState
        set(value) {
            if (loopState != value) {
                loopState = value
                changed(stateChanged = false)
            }
        }

    /** Increases whenever rendering may change, so UI layers can invalidate a frame. */
    public var revision: Long by mutableLongStateOf(0L)
        private set

    internal var frameDriverOwner: Any? by mutableStateOf(null)

    private val listenedSmilEvents: Set<String> by lazy {
        buildSet {
            for (spec in document.svgDocument.smilPlan.specs) {
                for (ts in spec.beginSpecs) if (ts is SmilTimeSpec.Event) add(ts.eventName)
                for (ts in spec.endSpecs) if (ts is SmilTimeSpec.Event) add(ts.eventName)
            }
        }
    }

    private var userPaused: Boolean = !autoPlay
    private var lastFrameNanos: Long? = null
    private var wallMillis = 0L
    private var wallNanosRemainder = 0L
    private var timelineRemainderMillis = 0.0
    private var hovered: List<SvgNode> = emptyList()
    private var active: List<SvgNode> = emptyList()
    private var pressedChain: List<SvgNode> = emptyList()
    private var events: List<SmilEventTrigger> = emptyList()
    private var transitions: List<CssTransitionRecord> = emptyList()
    private var dynamicCssAnimated = false
    private var dynamicCssDurationMillis: Long? = 0L
    private var snapshot: SvgInteractionState? = null

    /** The interaction snapshot to pass in [SvgRenderOptions.Builder.interactionState]. */
    public val interactionState: SvgInteractionState
        get() = snapshot ?: SvgInteractionState(
            hovered.toSet(), active.toSet(), events, transitions, wallMillis,
        ).also { snapshot = it }

    /** Returns [base] with this controller's timeline position and interaction state applied. */
    public fun renderOptions(base: SvgRenderOptions = SvgRenderOptions.Default): SvgRenderOptions =
        base.newBuilder().apply {
            sampleTimeMillis = currentTimeMillis
            interactionState = this@SvgAnimationController.interactionState
        }.build()

    /**
     * True while another frame can change rendering: a playing timeline that has not ended,
     * or a running CSS transition. When false, the UI can stop requesting frames until the next input.
     */
    public val needsFrames: Boolean
        get() {
            // Subscribe Compose snapshot observers (e.g. derivedStateOf) to transition and event changes.
            @Suppress("UNUSED_EXPRESSION")
            revision
            return transitions.any { it.endMillis() > wallMillis } || isPlaying && speed > 0f && timelineActive()
        }

    /** Starts or resumes the document timeline. */
    public fun play() {
        userPaused = false
        if (isPlaying) return
        var stateChanged = false
        if (!loop && timelineEnd()?.let { currentTimeMillis >= it } == true) {
            currentTimeMillis = 0L
            if (events.isNotEmpty()) {
                events = emptyList()
                stateChanged = true
            }
        }
        isPlaying = true
        if (transitions.isEmpty()) lastFrameNanos = null
        timelineRemainderMillis = 0.0
        changed(stateChanged = stateChanged)
    }

    /** Pauses the document timeline. CSS transitions keep running on the interaction clock. */
    public fun pause() {
        userPaused = true
        if (!isPlaying) return
        isPlaying = false
        if (transitions.isEmpty()) lastFrameNanos = null
        timelineRemainderMillis = 0.0
        changed(stateChanged = false)
    }

    /**
     * Clears the recorded frame timestamp so the next [advance] call anchors the frame clock
     * instead of adding elapsed idle time. Call this when restarting a frame loop after stopping
     * while [needsFrames] was false.
     */
    public fun resetFrameClock() {
        lastFrameNanos = null
        wallNanosRemainder = 0L
        timelineRemainderMillis = 0.0
    }

    /** Moves the document timeline to [timeMillis]. Seeking discards past event triggers after the new time. */
    public fun seekTo(timeMillis: Long) {
        require(timeMillis >= 0L) { "timeMillis must be non-negative: $timeMillis" }
        currentTimeMillis = timeMillis
        timelineRemainderMillis = 0.0
        val seconds = timeMillis / 1000.0
        if (events.any { it.timestampSeconds > seconds }) {
            events = events.filter { it.timestampSeconds <= seconds }
            changed(stateChanged = true)
        } else {
            changed(stateChanged = false)
        }
    }

    /**
     * Advances both clocks to [frameTimeNanos], a monotonic frame timestamp such as Compose's `withFrameNanos`.
     * The first call after construction, [play], [pause], or [resetFrameClock] only records the timestamp.
     */
    public fun advance(frameTimeNanos: Long) {
        val previous = lastFrameNanos
        lastFrameNanos = frameTimeNanos
        if (previous == null || frameTimeNanos <= previous) return
        val deltaNanos = frameTimeNanos - previous
        val totalWallNanos = wallNanosRemainder + deltaNanos
        wallMillis = addSaturatingMillis(wallMillis, totalWallNanos / 1_000_000L)
        wallNanosRemainder = totalWallNanos % 1_000_000L
        var stateChanged = false
        if (transitions.isNotEmpty()) {
            // Running transitions sample the interaction clock stored in the snapshot;
            // prune each expired transition immediately so it stops overriding !important/animations.
            stateChanged = true
            if (transitions.any { it.endMillis() <= wallMillis }) {
                transitions = transitions.filter { it.endMillis() > wallMillis }
            }
        }
        if (isPlaying && speed > 0f && (document.isAnimated || dynamicCssAnimated)) {
            val scaledDelta = (deltaNanos / 1_000_000.0) * speed.toDouble()
            if (scaledDelta.isFinite() && scaledDelta > 0.0) {
                timelineRemainderMillis += scaledDelta
                val stepMillis = if (timelineRemainderMillis >= MAX_TIMELINE_MILLIS.toDouble()) {
                    timelineRemainderMillis = 0.0
                    MAX_TIMELINE_MILLIS
                } else {
                    val whole = timelineRemainderMillis.toLong()
                    timelineRemainderMillis -= whole
                    whole
                }
                if (stepMillis > 0L) {
                    var next = addSaturatingMillis(currentTimeMillis, stepMillis)
                    val end = timelineEnd()
                    if (end != null && end > 0L && next >= end) {
                        if (loop) {
                            next %= end
                            if (events.isNotEmpty()) {
                                events = emptyList()
                                stateChanged = true
                            }
                        } else {
                            next = end
                            isPlaying = false
                            timelineRemainderMillis = 0.0
                        }
                    }
                    currentTimeMillis = next
                }
            }
        }
        changed(stateChanged)
    }

    private fun acceptsPointer(options: SvgRenderOptions): Boolean =
        document.input == SvgInput.Default &&
            (document.isInteractive || options.additionalCss != null || options.styleSheetLoader != null)

    /** Updates hover state for a pointer at ([x], [y]) in CSS layout coordinates of a render using [options]. */
    public fun pointerMove(x: Float, y: Float, options: SvgRenderOptions = SvgRenderOptions.Default) {
        if (!acceptsPointer(options)) return
        val chain = hitChain(x, y, options)
        if (chain.firstOrNull() === hovered.firstOrNull()) return
        updateState(options) {
            emit("mouseout", hovered)
            hovered = chain
            emit("mouseover", chain)
        }
    }

    /** Presses the pointer at ([x], [y]), activating `:active` and SMIL `mousedown` timing. */
    public fun pointerDown(x: Float, y: Float, options: SvgRenderOptions = SvgRenderOptions.Default) {
        if (!acceptsPointer(options)) return
        val chain = hitChain(x, y, options)
        updateState(options) {
            if (chain.firstOrNull() !== hovered.firstOrNull()) {
                emit("mouseout", hovered)
                hovered = chain
                emit("mouseover", chain)
            }
            active = chain
            pressedChain = chain
            emit("mousedown", chain)
        }
    }

    /** Releases the pointer at ([x], [y]). A release sharing an ancestor with the press target fires SMIL `click` timing. */
    public fun pointerUp(x: Float, y: Float, options: SvgRenderOptions = SvgRenderOptions.Default) {
        if (!acceptsPointer(options)) return
        val chain = hitChain(x, y, options)
        updateState(options) {
            if (chain.firstOrNull() !== hovered.firstOrNull()) {
                emit("mouseout", hovered)
                hovered = chain
                emit("mouseover", chain)
            }
            emit("mouseup", chain)
            if (pressedChain.isNotEmpty() && chain.isNotEmpty()) {
                // DOM UI Events: click dispatches on the lowest common ancestor of mousedown and mouseup targets.
                val pressedSet = pressedChain.toSet()
                val lcaIndex = chain.indexOfFirst { it in pressedSet }
                if (lcaIndex >= 0) emit("click", chain.subList(lcaIndex, chain.size))
            }
            active = emptyList()
            pressedChain = emptyList()
        }
    }

    /** Clears hover and press state when the pointer leaves the rendered area. */
    public fun pointerExit(options: SvgRenderOptions = SvgRenderOptions.Default) {
        if (hovered.isEmpty() && active.isEmpty() && pressedChain.isEmpty()) return
        updateState(options) {
            emit("mouseout", hovered)
            hovered = emptyList()
            active = emptyList()
            pressedChain = emptyList()
        }
    }

    private fun hitChain(x: Float, y: Float, options: SvgRenderOptions): List<SvgNode> =
        document.hitTestResult(x, y, renderOptions(options)).getOrNull()?.chain.orEmpty()

    private fun emit(name: String, chain: List<SvgNode>) {
        if (chain.isEmpty() || name !in listenedSmilEvents) return
        val time = currentTimeMillis / 1000.0
        // DOM events bubble, so each ancestor with an id is an event base (SMIL 3 §5.4.4).
        val added = chain.map { node -> SmilEventTrigger(node["id"] ?: node["xml:id"], node, name, time) }
        events = (events + added).takeLast(MAX_EVENT_TRIGGERS)
        if (!userPaused && !isPlaying && timelineActive()) {
            isPlaying = true
            if (transitions.isEmpty()) lastFrameNanos = null
            timelineRemainderMillis = 0.0
        }
    }

    private inline fun updateState(options: SvgRenderOptions, change: () -> Unit) {
        val before = interactionState
        change()
        snapshot = null
        transitions = try {
            computeTransitions(before, options)
        } catch (_: IllegalArgumentException) {
            transitions
        }
        changed(stateChanged = true)
    }

    private fun computeTransitions(before: SvgInteractionState, options: SvgRenderOptions): List<CssTransitionRecord> {
        if (document.input != SvgInput.Default) return transitions
        val svgDoc = document.svgDocument
        val layout = this.document.measureLayoutSize(options)
        val viewport = layout?.let { SvgViewport(it.width.toFloat(), it.height.toFloat(), dpi = options.renderDpi) }
        val styleSheets = if (options.styleSheetLoader != null || options.additionalCss != null) {
            SvgStyleSheets(svgDoc.styleSheetLinks, options.styleSheetLoader?.let { loader -> loader::load },
                options.additionalCss, this.document.maxBytes)
        } else null
        val defaultColor = options.currentColor.toCssColorString()
        val after = SvgInteractionState(hovered.toSet(), active.toSet(), events, emptyList(), wallMillis)
        val stripped = SvgInteractionState(before.hovered, before.active, before.events, emptyList(), wallMillis)
        fun styles(state: SvgInteractionState) = SvgStyles(
            svgDoc.root, mediaViewport = viewport, darkMode = options.darkMode, styleSheets = styleSheets,
            defaultFontFamily = options.defaultFontFamily, defaultColor = defaultColor,
            detachedSubtrees = svgDoc.detachedSubtrees, rootCssVariables = options.cssVariables,
            animationTimeMillis = currentTimeMillis, interaction = state, ownerDocument = svgDoc,
        )
        val beforeStyles = styles(stripped)
        val afterStyles = styles(after)
        val (afterCssAnimated, afterCssDuration) = afterStyles.cssAnimationSummary()
        dynamicCssAnimated = afterCssAnimated
        dynamicCssDurationMillis = afterCssDuration
        if (dynamicCssAnimated && !userPaused && !isPlaying && timelineActive()) {
            isPlaying = true
            if (transitions.isEmpty()) lastFrameNanos = null
            timelineRemainderMillis = 0.0
        }
        return startCssTransitions(
            svgDoc.root, beforeStyles::resolve, afterStyles::resolve, transitions, wallMillis, viewport, options.darkMode,
        )
    }

    private fun timelineEnd(): Long? {
        val smil = smilActiveUntilMillis(document.svgDocument.smilPlan, events) ?: return null
        val cssActive = document.cssAnimated || dynamicCssAnimated
        if (!cssActive) return smil
        val docCss = if (document.cssAnimated) document.cssDurationMillis else 0L
        val dynCss = if (dynamicCssAnimated) dynamicCssDurationMillis else 0L
        if (docCss == null || dynCss == null) return null
        return maxOf(smil, docCss, dynCss)
    }

    private fun timelineActive(): Boolean {
        if (!document.isAnimated && !dynamicCssAnimated) return false
        val end = timelineEnd() ?: return true
        return loop && end > 0L || currentTimeMillis < end
    }

    private fun changed(stateChanged: Boolean) {
        if (stateChanged) snapshot = null
        revision++
    }

    private fun addSaturatingMillis(base: Long, delta: Long): Long {
        if (delta <= 0L) return base
        val remaining = MAX_TIMELINE_MILLIS - base
        return if (delta >= remaining) MAX_TIMELINE_MILLIS else base + delta
    }

    private companion object {
        const val MAX_EVENT_TRIGGERS = 256
        const val MAX_TIMELINE_MILLIS = Long.MAX_VALUE / 2L
    }
}
