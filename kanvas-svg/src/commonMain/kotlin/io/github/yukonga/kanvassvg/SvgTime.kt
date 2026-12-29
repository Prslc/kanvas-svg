package io.github.yukonga.kanvassvg

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.round
import kotlin.math.ulp

// Correct only rounding noise at an integer boundary (unit conversion, duration ×
// iterations, then addition of a delay). A positive fraction must not become zero.
internal fun svgSnapInteger(value: Double): Double {
    if (!value.isFinite()) return value
    val nearest = round(value)
    if (nearest == value || nearest == 0.0) return value
    return if (abs(value - nearest) <= 4.0 * value.ulp) nearest else value
}

/** First clock sample outside a finite half-open active interval. */
internal fun svgTimeCeilMillis(seconds: Double): Long = ceil(svgSnapInteger(seconds * 1000.0)).toLong().coerceAtLeast(0L)
